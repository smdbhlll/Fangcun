//! One Android native window, one graphics queue and one reusable command buffer.
//! All entry points and teardown run on the same dedicated render thread.
use crate::scene;
use ash::{khr, vk, Device, Entry, Instance};
use std::{io::Cursor, mem::size_of, ptr};

type Result<T> = std::result::Result<T, vk::Result>;
pub const LAYERS: u32 = 96;
pub const EDGE: usize = 256;
const ATLAS: vk::ImageSubresourceRange = vk::ImageSubresourceRange {
    aspect_mask: vk::ImageAspectFlags::COLOR,
    base_mip_level: 0,
    level_count: 1,
    base_array_layer: 0,
    layer_count: LAYERS,
};

struct Window {
    instance: Instance,
    api: khr::surface::Instance,
    surface: vk::SurfaceKHR,
}

impl Drop for Window {
    fn drop(&mut self) {
        unsafe {
            self.api.destroy_surface(self.surface, None);
            self.instance.destroy_instance(None);
        }
    }
}

impl Window {
    unsafe fn open(window: *mut vk::ANativeWindow) -> Result<Self> {
        let entry = Entry::linked();
        let extensions = [
            khr::surface::NAME.as_ptr(),
            khr::android_surface::NAME.as_ptr(),
        ];
        let app = vk::ApplicationInfo::default()
            .application_name(c"Fangcun")
            .api_version(vk::API_VERSION_1_0);
        let info = vk::InstanceCreateInfo::default()
            .enabled_extension_names(&extensions)
            .application_info(&app);
        let instance = entry.create_instance(&info, None)?;
        let api = khr::surface::Instance::new(&entry, &instance);
        let mut target = Window {
            instance,
            api,
            surface: vk::SurfaceKHR::null(),
        };
        target.surface = khr::android_surface::Instance::new(&entry, &target.instance)
            .create_android_surface(
                &vk::AndroidSurfaceCreateInfoKHR::default().window(window),
                None,
            )?;
        Ok(target)
    }

    unsafe fn adapter(&self) -> Result<(vk::PhysicalDevice, u32)> {
        for gpu in self.instance.enumerate_physical_devices()? {
            let queues = self
                .instance
                .get_physical_device_queue_family_properties(gpu);
            for (i, queue) in queues.iter().enumerate() {
                if queue.queue_flags.contains(vk::QueueFlags::GRAPHICS)
                    && self
                        .api
                        .get_physical_device_surface_support(gpu, i as u32, self.surface)?
                {
                    return Ok((gpu, i as u32));
                }
            }
        }
        Err(vk::Result::ERROR_FEATURE_NOT_PRESENT)
    }
}

#[derive(Default)]
struct Resources {
    swapchain: vk::SwapchainKHR,
    views: Vec<vk::ImageView>,
    frames: Vec<vk::Framebuffer>,
    ready: Vec<vk::Semaphore>,
    available: vk::Semaphore,
    finished: vk::Fence,
    pool: vk::CommandPool,
    cmd: vk::CommandBuffer,
    pass: vk::RenderPass,
    layout: vk::PipelineLayout,
    pipeline: vk::Pipeline,
    set_layout: vk::DescriptorSetLayout,
    descriptors: vk::DescriptorPool,
    set: vk::DescriptorSet,
    sampler: vk::Sampler,
    image: vk::Image,
    image_memory: vk::DeviceMemory,
    atlas: vk::ImageView,
    initialized: bool,
    buffer: vk::Buffer,
    buffer_memory: vk::DeviceMemory,
    capacity: usize,
    mapped: *mut u8,
}

pub struct Upload {
    pub index: usize,
    pub layer: usize,
}

pub struct Renderer {
    window: Window,
    device: Device,
    gpu: vk::PhysicalDevice,
    queue: vk::Queue,
    swap: khr::swapchain::Device,
    extent: vk::Extent2D,
    res: Resources,
    rgb565: bool,
}

impl Drop for Renderer {
    fn drop(&mut self) {
        // All handles start null, so a failure half-way through setup follows this same path.
        unsafe {
            let d = &self.device;
            let r = &self.res;
            let _ = d.device_wait_idle();
            d.destroy_command_pool(r.pool, None);
            d.destroy_fence(r.finished, None);
            d.destroy_semaphore(r.available, None);
            for &sem in &r.ready {
                d.destroy_semaphore(sem, None);
            }
            for &frame in &r.frames {
                d.destroy_framebuffer(frame, None);
            }
            for &view in &r.views {
                d.destroy_image_view(view, None);
            }
            d.destroy_pipeline(r.pipeline, None);
            d.destroy_pipeline_layout(r.layout, None);
            d.destroy_descriptor_pool(r.descriptors, None);
            d.destroy_descriptor_set_layout(r.set_layout, None);
            d.destroy_render_pass(r.pass, None);
            d.destroy_image_view(r.atlas, None);
            d.destroy_image(r.image, None);
            d.free_memory(r.image_memory, None);
            d.destroy_sampler(r.sampler, None);
            d.destroy_buffer(r.buffer, None);
            d.free_memory(r.buffer_memory, None);
            self.swap.destroy_swapchain(r.swapchain, None);
            d.destroy_device(None);
        }
    }
}

impl Renderer {
    pub unsafe fn new(native: *mut vk::ANativeWindow, width: u32, height: u32) -> Result<Self> {
        let window = Window::open(native)?;
        let (gpu, family) = window.adapter()?;
        let queues = [vk::DeviceQueueCreateInfo::default()
            .queue_family_index(family)
            .queue_priorities(&[1.0])];
        let extensions = [khr::swapchain::NAME.as_ptr()];
        let info = vk::DeviceCreateInfo::default()
            .queue_create_infos(&queues)
            .enabled_extension_names(&extensions);
        let device = window.instance.create_device(gpu, &info, None)?;
        let queue = device.get_device_queue(family, 0);
        let swap = khr::swapchain::Device::new(&window.instance, &device);
        let extent = vk::Extent2D { width, height };
        let mut renderer = Renderer {
            window,
            device,
            gpu,
            queue,
            swap,
            extent,
            res: Resources::default(),
            rgb565: false,
        };
        renderer.setup(family)?;
        Ok(renderer)
    }

    unsafe fn setup(&mut self, family: u32) -> Result<()> {
        let d = &self.device;
        let w = &self.window;
        let r = &mut self.res;
        let caps = w
            .api
            .get_physical_device_surface_capabilities(self.gpu, w.surface)?;
        let format = w
            .api
            .get_physical_device_surface_formats(self.gpu, w.surface)?
            .into_iter()
            .find(|f| {
                matches!(
                    f.format,
                    vk::Format::R8G8B8A8_UNORM | vk::Format::B8G8R8A8_UNORM
                ) && f.color_space == vk::ColorSpaceKHR::SRGB_NONLINEAR
            })
            .ok_or(vk::Result::ERROR_FORMAT_NOT_SUPPORTED)?;
        let alpha = [
            vk::CompositeAlphaFlagsKHR::OPAQUE,
            vk::CompositeAlphaFlagsKHR::INHERIT,
            vk::CompositeAlphaFlagsKHR::PRE_MULTIPLIED,
        ]
        .into_iter()
        .find(|a| caps.supported_composite_alpha.contains(*a))
        .ok_or(vk::Result::ERROR_FEATURE_NOT_PRESENT)?;
        let mut count = caps.min_image_count.max(3);
        if caps.max_image_count != 0 {
            count = count.min(caps.max_image_count);
        }
        let swap_info = vk::SwapchainCreateInfoKHR::default()
            .surface(w.surface)
            .min_image_count(count)
            .image_format(format.format)
            .image_color_space(format.color_space)
            .image_extent(self.extent)
            .image_array_layers(1)
            .image_usage(vk::ImageUsageFlags::COLOR_ATTACHMENT)
            .pre_transform(caps.current_transform)
            .composite_alpha(alpha)
            .clipped(true)
            .present_mode(vk::PresentModeKHR::FIFO);
        r.swapchain = self.swap.create_swapchain(&swap_info, None)?;
        let attachment = [vk::AttachmentDescription::default()
            .format(format.format)
            .samples(vk::SampleCountFlags::TYPE_1)
            .load_op(vk::AttachmentLoadOp::CLEAR)
            .store_op(vk::AttachmentStoreOp::STORE)
            .initial_layout(vk::ImageLayout::UNDEFINED)
            .final_layout(vk::ImageLayout::PRESENT_SRC_KHR)];
        let target = [
            vk::AttachmentReference::default().layout(vk::ImageLayout::COLOR_ATTACHMENT_OPTIMAL)
        ];
        let subpass = [vk::SubpassDescription::default()
            .pipeline_bind_point(vk::PipelineBindPoint::GRAPHICS)
            .color_attachments(&target)];
        let dependency = [vk::SubpassDependency::default()
            .src_subpass(vk::SUBPASS_EXTERNAL)
            .src_stage_mask(vk::PipelineStageFlags::COLOR_ATTACHMENT_OUTPUT)
            .dst_stage_mask(vk::PipelineStageFlags::COLOR_ATTACHMENT_OUTPUT)
            .dst_access_mask(vk::AccessFlags::COLOR_ATTACHMENT_WRITE)];
        r.pass = d.create_render_pass(
            &vk::RenderPassCreateInfo::default()
                .attachments(&attachment)
                .subpasses(&subpass)
                .dependencies(&dependency),
            None,
        )?;
        for image in self.swap.get_swapchain_images(r.swapchain)? {
            let view = d.create_image_view(
                &vk::ImageViewCreateInfo::default()
                    .image(image)
                    .view_type(vk::ImageViewType::TYPE_2D)
                    .format(format.format)
                    .subresource_range(ATLAS.layer_count(1)),
                None,
            )?;
            r.views.push(view);
            let frame = d.create_framebuffer(
                &vk::FramebufferCreateInfo::default()
                    .render_pass(r.pass)
                    .attachments(&[view])
                    .width(self.extent.width)
                    .height(self.extent.height)
                    .layers(1),
                None,
            )?;
            r.frames.push(frame);
            // Presentation consumes a semaphore asynchronously. Reuse it only after reacquiring that image.
            r.ready
                .push(d.create_semaphore(&vk::SemaphoreCreateInfo::default(), None)?);
        }
        r.available = d.create_semaphore(&vk::SemaphoreCreateInfo::default(), None)?;
        r.finished = d.create_fence(
            &vk::FenceCreateInfo::default().flags(vk::FenceCreateFlags::SIGNALED),
            None,
        )?;
        r.pool = d.create_command_pool(
            &vk::CommandPoolCreateInfo::default().queue_family_index(family),
            None,
        )?;
        r.cmd = d.allocate_command_buffers(
            &vk::CommandBufferAllocateInfo::default()
                .command_pool(r.pool)
                .level(vk::CommandBufferLevel::PRIMARY)
                .command_buffer_count(1),
        )?[0];
        self.create_atlas()?;
        self.create_pipeline()
    }

    unsafe fn allocate(
        &self,
        req: vk::MemoryRequirements,
        flags: vk::MemoryPropertyFlags,
    ) -> Result<vk::DeviceMemory> {
        let props = self
            .window
            .instance
            .get_physical_device_memory_properties(self.gpu);
        let index = (0..props.memory_type_count)
            .find(|i| {
                req.memory_type_bits & (1 << i) != 0
                    && props.memory_types[*i as usize]
                        .property_flags
                        .contains(flags)
            })
            .ok_or(vk::Result::ERROR_FEATURE_NOT_PRESENT)?;
        self.device.allocate_memory(
            &vk::MemoryAllocateInfo::default()
                .allocation_size(req.size)
                .memory_type_index(index),
            None,
        )
    }

    unsafe fn create_atlas(&mut self) -> Result<()> {
        let d = &self.device;
        let features = self
            .window
            .instance
            .get_physical_device_format_properties(self.gpu, vk::Format::R5G6B5_UNORM_PACK16);
        self.rgb565 = features
            .optimal_tiling_features
            .contains(vk::FormatFeatureFlags::SAMPLED_IMAGE_FILTER_LINEAR);
        let format = if self.rgb565 {
            vk::Format::R5G6B5_UNORM_PACK16
        } else {
            vk::Format::R8G8B8A8_UNORM
        };
        let extent = vk::Extent3D {
            width: EDGE as u32,
            height: EDGE as u32,
            depth: 1,
        };
        self.res.image = d.create_image(
            &vk::ImageCreateInfo::default()
                .image_type(vk::ImageType::TYPE_2D)
                .format(format)
                .extent(extent)
                .mip_levels(1)
                .array_layers(LAYERS)
                .samples(vk::SampleCountFlags::TYPE_1)
                .tiling(vk::ImageTiling::OPTIMAL)
                .usage(vk::ImageUsageFlags::SAMPLED | vk::ImageUsageFlags::TRANSFER_DST),
            None,
        )?;
        self.res.image_memory = self.allocate(
            d.get_image_memory_requirements(self.res.image),
            vk::MemoryPropertyFlags::DEVICE_LOCAL,
        )?;
        let r = &mut self.res;
        d.bind_image_memory(r.image, r.image_memory, 0)?;
        r.atlas = d.create_image_view(
            &vk::ImageViewCreateInfo::default()
                .image(r.image)
                .view_type(vk::ImageViewType::TYPE_2D_ARRAY)
                .format(format)
                .subresource_range(ATLAS),
            None,
        )?;
        let clamp = vk::SamplerAddressMode::CLAMP_TO_EDGE;
        r.sampler = d.create_sampler(
            &vk::SamplerCreateInfo::default()
                .mag_filter(vk::Filter::LINEAR)
                .min_filter(vk::Filter::LINEAR)
                .address_mode_u(clamp)
                .address_mode_v(clamp)
                .address_mode_w(clamp),
            None,
        )?;
        let kind = vk::DescriptorType::COMBINED_IMAGE_SAMPLER;
        let bindings = [vk::DescriptorSetLayoutBinding::default()
            .descriptor_type(kind)
            .descriptor_count(1)
            .stage_flags(vk::ShaderStageFlags::FRAGMENT)];
        r.set_layout = d.create_descriptor_set_layout(
            &vk::DescriptorSetLayoutCreateInfo::default().bindings(&bindings),
            None,
        )?;
        let sizes = [vk::DescriptorPoolSize {
            ty: kind,
            descriptor_count: 1,
        }];
        r.descriptors = d.create_descriptor_pool(
            &vk::DescriptorPoolCreateInfo::default()
                .max_sets(1)
                .pool_sizes(&sizes),
            None,
        )?;
        r.set = d.allocate_descriptor_sets(
            &vk::DescriptorSetAllocateInfo::default()
                .descriptor_pool(r.descriptors)
                .set_layouts(&[r.set_layout]),
        )?[0];
        let image = [vk::DescriptorImageInfo::default()
            .sampler(r.sampler)
            .image_view(r.atlas)
            .image_layout(vk::ImageLayout::SHADER_READ_ONLY_OPTIMAL)];
        d.update_descriptor_sets(
            &[vk::WriteDescriptorSet::default()
                .dst_set(r.set)
                .descriptor_type(kind)
                .image_info(&image)],
            &[],
        );
        Ok(())
    }

    unsafe fn create_pipeline(&mut self) -> Result<()> {
        let d = &self.device;
        let push = [vk::PushConstantRange::default()
            .stage_flags(vk::ShaderStageFlags::VERTEX)
            .size(24)];
        let r = &mut self.res;
        r.layout = d.create_pipeline_layout(
            &vk::PipelineLayoutCreateInfo::default()
                .set_layouts(&[r.set_layout])
                .push_constant_ranges(&push),
            None,
        )?;
        let shader = |bytes: &[u8]| {
            let words = ash::util::read_spv(&mut Cursor::new(bytes))
                .map_err(|_| vk::Result::ERROR_INITIALIZATION_FAILED)?;
            d.create_shader_module(&vk::ShaderModuleCreateInfo::default().code(&words), None)
        };
        let vert = shader(include_bytes!(concat!(env!("OUT_DIR"), "/map.vert.spv")))?;
        let frag = shader(include_bytes!(concat!(env!("OUT_DIR"), "/map.frag.spv")))
            .inspect_err(|_| d.destroy_shader_module(vert, None))?;
        let stages = [
            vk::PipelineShaderStageCreateInfo::default()
                .stage(vk::ShaderStageFlags::VERTEX)
                .module(vert)
                .name(c"main"),
            vk::PipelineShaderStageCreateInfo::default()
                .stage(vk::ShaderStageFlags::FRAGMENT)
                .module(frag)
                .name(c"main"),
        ];
        let binding = [vk::VertexInputBindingDescription::default()
            .stride(size_of::<scene::Instance>() as u32)
            .input_rate(vk::VertexInputRate::INSTANCE)];
        let attr = |location, format, offset| vk::VertexInputAttributeDescription {
            location,
            binding: 0,
            format,
            offset,
        };
        let attributes = [
            attr(0, vk::Format::R32G32B32A32_SFLOAT, 0),
            attr(1, vk::Format::R32G32B32A32_SFLOAT, 16),
            attr(2, vk::Format::R32_UINT, 32),
            attr(3, vk::Format::R32_SINT, 36),
        ];
        let input = vk::PipelineVertexInputStateCreateInfo::default()
            .vertex_binding_descriptions(&binding)
            .vertex_attribute_descriptions(&attributes);
        let topology = vk::PipelineInputAssemblyStateCreateInfo::default()
            .topology(vk::PrimitiveTopology::TRIANGLE_STRIP);
        let viewports = [vk::Viewport::default()
            .width(self.extent.width as f32)
            .height(self.extent.height as f32)
            .max_depth(1.0)];
        let scissors = [vk::Rect2D::default().extent(self.extent)];
        let viewport = vk::PipelineViewportStateCreateInfo::default()
            .viewports(&viewports)
            .scissors(&scissors);
        let raster = vk::PipelineRasterizationStateCreateInfo::default().line_width(1.0);
        let sampling = vk::PipelineMultisampleStateCreateInfo::default()
            .rasterization_samples(vk::SampleCountFlags::TYPE_1);
        let blend_state = [vk::PipelineColorBlendAttachmentState::default()
            .blend_enable(true)
            .src_color_blend_factor(vk::BlendFactor::SRC_ALPHA)
            .dst_color_blend_factor(vk::BlendFactor::ONE_MINUS_SRC_ALPHA)
            .src_alpha_blend_factor(vk::BlendFactor::ONE)
            .dst_alpha_blend_factor(vk::BlendFactor::ONE_MINUS_SRC_ALPHA)
            .color_write_mask(vk::ColorComponentFlags::RGBA)];
        let blend = vk::PipelineColorBlendStateCreateInfo::default().attachments(&blend_state);
        let info = vk::GraphicsPipelineCreateInfo::default()
            .stages(&stages)
            .vertex_input_state(&input)
            .input_assembly_state(&topology)
            .viewport_state(&viewport)
            .rasterization_state(&raster)
            .multisample_state(&sampling)
            .color_blend_state(&blend)
            .layout(r.layout)
            .render_pass(r.pass);
        let result = d.create_graphics_pipelines(vk::PipelineCache::null(), &[info], None);
        d.destroy_shader_module(vert, None);
        d.destroy_shader_module(frag, None);
        r.pipeline = result.map_err(|(_, error)| error)?[0];
        Ok(())
    }

    unsafe fn ensure_buffer(&mut self, length: usize) -> Result<()> {
        if length <= self.res.capacity {
            return Ok(());
        }
        let d = &self.device;
        let r = &mut self.res;
        d.destroy_buffer(std::mem::take(&mut r.buffer), None);
        d.free_memory(std::mem::take(&mut r.buffer_memory), None);
        r.capacity = length.next_power_of_two().max(65536);
        r.buffer = d.create_buffer(
            &vk::BufferCreateInfo::default()
                .size(r.capacity as u64)
                .usage(vk::BufferUsageFlags::VERTEX_BUFFER | vk::BufferUsageFlags::TRANSFER_SRC),
            None,
        )?;
        let req = d.get_buffer_memory_requirements(r.buffer);
        self.res.buffer_memory = self.allocate(
            req,
            vk::MemoryPropertyFlags::HOST_VISIBLE | vk::MemoryPropertyFlags::HOST_COHERENT,
        )?;
        let r = &mut self.res;
        d.bind_buffer_memory(r.buffer, r.buffer_memory, 0)?;
        r.mapped = d
            .map_memory(r.buffer_memory, 0, req.size, vk::MemoryMapFlags::empty())?
            .cast();
        Ok(())
    }

    pub fn tile_bytes(&self) -> usize {
        EDGE * EDGE * if self.rgb565 { 2 } else { 4 }
    }

    unsafe fn upload(&mut self, layers: &[Upload], offset: usize) {
        let bytes = self.tile_bytes();
        let r = &mut self.res;
        if r.initialized && layers.is_empty() {
            return;
        }
        let d = &self.device;
        let shader = vk::ImageLayout::SHADER_READ_ONLY_OPTIMAL;
        let transfer = vk::ImageLayout::TRANSFER_DST_OPTIMAL;
        let barrier = vk::ImageMemoryBarrier::default()
            .image(r.image)
            .subresource_range(ATLAS)
            .src_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
            .dst_queue_family_index(vk::QUEUE_FAMILY_IGNORED);
        let first = barrier
            .old_layout(if r.initialized {
                shader
            } else {
                vk::ImageLayout::UNDEFINED
            })
            .new_layout(transfer)
            .dst_access_mask(vk::AccessFlags::TRANSFER_WRITE);
        d.cmd_pipeline_barrier(
            r.cmd,
            vk::PipelineStageFlags::TOP_OF_PIPE,
            vk::PipelineStageFlags::TRANSFER,
            vk::DependencyFlags::empty(),
            &[],
            &[],
            &[first],
        );
        r.initialized = true;
        if !layers.is_empty() {
            let copies: Vec<_> = layers
                .iter()
                .enumerate()
                .map(|(i, upload)| {
                    vk::BufferImageCopy::default()
                        .buffer_offset((offset + i * bytes) as u64)
                        .image_subresource(
                            vk::ImageSubresourceLayers::default()
                                .aspect_mask(vk::ImageAspectFlags::COLOR)
                                .base_array_layer(upload.layer as u32)
                                .layer_count(1),
                        )
                        .image_extent(vk::Extent3D {
                            width: EDGE as u32,
                            height: EDGE as u32,
                            depth: 1,
                        })
                })
                .collect();
            d.cmd_copy_buffer_to_image(r.cmd, r.buffer, r.image, transfer, &copies);
        }
        let second = barrier
            .old_layout(transfer)
            .new_layout(shader)
            .src_access_mask(vk::AccessFlags::TRANSFER_WRITE)
            .dst_access_mask(vk::AccessFlags::SHADER_READ);
        d.cmd_pipeline_barrier(
            r.cmd,
            vk::PipelineStageFlags::TRANSFER,
            vk::PipelineStageFlags::FRAGMENT_SHADER,
            vk::DependencyFlags::empty(),
            &[],
            &[],
            &[second],
        );
    }

    // After the previous fence signals, bitmap rows can go directly into mapped
    // staging memory. The vertex data and the tile upload region never overlap.
    pub unsafe fn prepare(
        &mut self,
        instances: &[scene::Instance],
        count: usize,
    ) -> Result<&mut [u8]> {
        self.device
            .wait_for_fences(&[self.res.finished], true, 1_000_000_000)?;
        let vertices = std::mem::size_of_val(instances);
        let pixels = self.tile_bytes() * count;
        self.ensure_buffer((vertices + pixels).max(1))?;
        let mapped = self.res.mapped;
        ptr::copy_nonoverlapping(instances.as_ptr().cast::<u8>(), mapped, vertices);
        Ok(std::slice::from_raw_parts_mut(mapped.add(vertices), pixels))
    }

    pub unsafe fn draw(
        &mut self,
        camera: &scene::Camera,
        paper: u32,
        instances: &[scene::Instance],
        layers: &[Upload],
    ) -> Result<()> {
        let timeout = 1_000_000_000;
        let r = &self.res;
        let (index, _) =
            self.swap
                .acquire_next_image(r.swapchain, timeout, r.available, vk::Fence::null())?;
        self.device
            .reset_command_pool(r.pool, vk::CommandPoolResetFlags::empty())?;
        self.device.begin_command_buffer(
            r.cmd,
            &vk::CommandBufferBeginInfo::default()
                .flags(vk::CommandBufferUsageFlags::ONE_TIME_SUBMIT),
        )?;
        self.upload(layers, std::mem::size_of_val(instances));
        let r = &self.res;
        let d = &self.device;
        let channel = |shift: u32| ((paper >> shift) & 255) as f32 / 255.0;
        let clear = vk::ClearColorValue {
            float32: [channel(16), channel(8), channel(0), 1.0],
        };
        d.cmd_begin_render_pass(
            r.cmd,
            &vk::RenderPassBeginInfo::default()
                .render_pass(r.pass)
                .framebuffer(r.frames[index as usize])
                .render_area(vk::Rect2D::default().extent(self.extent))
                .clear_values(&[vk::ClearValue { color: clear }]),
            vk::SubpassContents::INLINE,
        );
        if !instances.is_empty() {
            let graphics = vk::PipelineBindPoint::GRAPHICS;
            d.cmd_bind_pipeline(r.cmd, graphics, r.pipeline);
            d.cmd_bind_vertex_buffers(r.cmd, 0, &[r.buffer], &[0]);
            d.cmd_bind_descriptor_sets(r.cmd, graphics, r.layout, 0, &[r.set], &[]);
            let transform = camera.transform(self.extent.width, self.extent.height);
            let push = std::slice::from_raw_parts(transform.as_ptr().cast(), size_of::<[f32; 6]>());
            d.cmd_push_constants(r.cmd, r.layout, vk::ShaderStageFlags::VERTEX, 0, push);
            d.cmd_draw(r.cmd, 4, instances.len() as u32, 0, 0);
        }
        d.cmd_end_render_pass(r.cmd);
        d.end_command_buffer(r.cmd)?;
        d.reset_fences(&[r.finished])?;
        let ready = [r.ready[index as usize]];
        d.queue_submit(
            self.queue,
            &[vk::SubmitInfo::default()
                .wait_semaphores(&[r.available])
                .wait_dst_stage_mask(&[vk::PipelineStageFlags::COLOR_ATTACHMENT_OUTPUT])
                .command_buffers(&[r.cmd])
                .signal_semaphores(&ready)],
            r.finished,
        )?;
        self.swap.queue_present(
            self.queue,
            &vk::PresentInfoKHR::default()
                .wait_semaphores(&ready)
                .swapchains(&[r.swapchain])
                .image_indices(&[index]),
        )?;
        Ok(())
    }
}

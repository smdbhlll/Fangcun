//! JNI calls are serialized on a dedicated Java render thread. Its thread-local state
//! owns the Vulkan device, so a stale or repeated close never dereferences a pointer.
use crate::scene::{Camera, Instance, Line};
use crate::vulkan::{Renderer, Upload, EDGE, LAYERS};
use ash::vk;
use jni::{
    objects::{JDoubleArray, JObject, JObjectArray},
    sys, JNIEnv,
};
use std::{cell::RefCell, error::Error, ffi::c_void, panic::AssertUnwindSafe, ptr};

type Result<T> = std::result::Result<T, Box<dyn Error>>;

#[link(name = "android")]
extern "C" {
    fn ANativeWindow_fromSurface(
        env: *mut sys::JNIEnv,
        surface: sys::jobject,
    ) -> *mut vk::ANativeWindow;
    fn ANativeWindow_release(window: *mut vk::ANativeWindow);
}

#[repr(C)]
#[derive(Default)]
struct BitmapInfo {
    width: u32,
    height: u32,
    stride: u32,
    format: i32,
    flags: u32,
}

#[link(name = "jnigraphics")]
extern "C" {
    fn AndroidBitmap_getInfo(
        env: *mut sys::JNIEnv,
        obj: sys::jobject,
        info: *mut BitmapInfo,
    ) -> i32;
    fn AndroidBitmap_lockPixels(
        env: *mut sys::JNIEnv,
        obj: sys::jobject,
        pixels: *mut *mut c_void,
    ) -> i32;
    fn AndroidBitmap_unlockPixels(env: *mut sys::JNIEnv, obj: sys::jobject) -> i32;
}

fn copy_tile(env: &JNIEnv, bitmap: &JObject, out: &mut [u8]) -> Result<()> {
    let env = env.get_raw();
    let obj = bitmap.as_raw();
    let mut info = BitmapInfo::default();
    let mut pixels = ptr::null_mut();
    if unsafe { AndroidBitmap_getInfo(env, obj, &mut info) } != 0
        || info.width as usize != EDGE
        || info.height as usize != EDGE
    {
        return Err("Expected a 256px map tile".into());
    }
    let stride = info.stride as usize;
    let source_bytes = match info.format {
        1 => 4, // ANDROID_BITMAP_FORMAT_RGBA_8888
        4 => 2, // ANDROID_BITMAP_FORMAT_RGB_565
        _ => return Err("Unsupported map tile format".into()),
    };
    let target_bytes = out.len() / (EDGE * EDGE);
    if stride < EDGE * source_bytes
        || unsafe { AndroidBitmap_lockPixels(env, obj, &mut pixels) } != 0
    {
        return Err("Cannot lock map tile".into());
    }
    // This immutable bitmap stays strongly referenced for the entire lock.
    let data = unsafe { std::slice::from_raw_parts(pixels.cast::<u8>(), stride * EDGE) };
    for (row, dst) in data
        .chunks_exact(stride)
        .zip(out.chunks_exact_mut(EDGE * target_bytes))
    {
        let row = &row[..EDGE * source_bytes];
        if source_bytes == target_bytes {
            dst.copy_from_slice(row);
        } else if target_bytes == 2 {
            for (rgba, pair) in row.chunks_exact(4).zip(dst.chunks_exact_mut(2)) {
                let packed = ((rgba[0] as u16 >> 3) << 11)
                    | ((rgba[1] as u16 >> 2) << 5)
                    | (rgba[2] as u16 >> 3);
                pair.copy_from_slice(&packed.to_le_bytes());
            }
        } else {
            for (pair, rgba) in row.chunks_exact(2).zip(dst.chunks_exact_mut(4)) {
                let value = u16::from_le_bytes([pair[0], pair[1]]);
                let r = (value >> 11) as u8;
                let g = ((value >> 5) & 63) as u8;
                let b = (value & 31) as u8;
                rgba.copy_from_slice(&[r << 3 | r >> 2, g << 2 | g >> 4, b << 3 | b >> 2, 255]);
            }
        }
    }
    unsafe {
        AndroidBitmap_unlockPixels(env, obj);
    }
    Ok(())
}

fn doubles(env: &JNIEnv, array: &JDoubleArray) -> Result<Vec<f64>> {
    let mut result = vec![0.0; env.get_array_length(array)? as usize];
    env.get_double_array_region(array, 0, &mut result)?;
    if !result.iter().all(|v| v.is_finite()) {
        return Err("Non-finite map coordinates".into());
    }
    Ok(result)
}

#[derive(Default, Clone, Copy)]
struct Slot {
    bitmap: Option<i32>,
    last_used: u64,
}

struct Map {
    gpu: Renderer,
    network: Vec<Line>,
    route: Vec<Line>,
    frame: u64,
    slots: [Slot; LAYERS as usize],
    instances: Vec<Instance>,
    uploads: Vec<Upload>,
}

impl Map {
    fn tiles(&mut self, rects: &[f64], filter: u32) -> Result<()> {
        // Protect hits before choosing eviction candidates, regardless of draw order.
        self.uploads.clear();
        for rect in rects.chunks_exact(9) {
            if let Some(slot) = self
                .slots
                .iter_mut()
                .find(|s| s.bitmap == Some(rect[8] as i32))
            {
                slot.last_used = self.frame;
            }
        }
        for (index, rect) in rects.chunks_exact(9).enumerate() {
            let id = rect[8] as i32;
            let layer = if let Some(hit) = self.slots.iter().position(|s| s.bitmap == Some(id)) {
                hit
            } else {
                let (slot, _) = self
                    .slots
                    .iter()
                    .enumerate()
                    .filter(|(_, s)| s.last_used != self.frame)
                    .min_by_key(|(_, s)| s.last_used)
                    .ok_or("Tile atlas full")?;
                self.uploads.push(Upload { index, layer: slot });
                slot
            };
            self.slots[layer] = Slot {
                bitmap: Some(id),
                last_used: self.frame,
            };
            self.instances.push(Instance::tile(rect, layer, filter));
        }
        Ok(())
    }
}

thread_local! {
    static MAP: RefCell<Option<Map>> = const { RefCell::new(None) };
}

fn checked(mut env: JNIEnv, call: impl FnOnce(&mut JNIEnv) -> Result<()>) {
    let outcome = std::panic::catch_unwind(AssertUnwindSafe(|| call(&mut env)));
    let error = match outcome {
        Ok(Ok(())) => return,
        Ok(Err(e)) => e.to_string(),
        Err(_) => "Native map error".to_owned(),
    };
    if !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new("java/lang/IllegalStateException", error);
    }
}

#[no_mangle]
pub extern "system" fn Java_org_fangcun_map_NativeMap_open(
    env: JNIEnv,
    _: JObject,
    surface: JObject,
    width: i32,
    height: i32,
) {
    checked(env, |env| {
        let native = unsafe { ANativeWindow_fromSurface(env.get_raw(), surface.as_raw()) };
        if native.is_null() {
            return Err("Invalid Android surface".into());
        }
        let gpu = unsafe { Renderer::new(native, width as u32, height as u32) };
        // VK_KHR_android_surface acquires its own reference on success.
        unsafe {
            ANativeWindow_release(native);
        }
        let gpu = gpu.map_err(|err| format!("Vulkan initialization: {err:?}"))?;
        MAP.set(Some(Map {
            gpu,
            network: Vec::new(),
            route: Vec::new(),
            frame: 0,
            slots: [Slot::default(); LAYERS as usize],
            instances: Vec::new(),
            uploads: Vec::new(),
        }));
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_org_fangcun_map_NativeMap_draw(
    env: JNIEnv,
    _: JObject,
    params: JDoubleArray,
    network: JDoubleArray,
    route: JDoubleArray,
    tiles: JDoubleArray,
    images: JObjectArray,
    circles: JDoubleArray,
) {
    checked(env, |env| {
        MAP.with_borrow_mut(|slot| {
            let map = slot.as_mut().ok_or("Missing Vulkan surface")?;
            let data = doubles(env, &params)?;
            if data.len() != 24 || data[2] <= 0.0 || !(0.0..=24.0).contains(&data[8]) {
                return Err("Invalid camera".into());
            }
            if !network.is_null() {
                map.network = Line::decode(&doubles(env, &network)?)?;
            }
            if !route.is_null() {
                map.route = Line::decode(&doubles(env, &route)?)?;
            }
            map.frame += 1;
            map.instances.clear();
            let camera = Camera::new(&data);
            let paper = data[13] as i32 as u32;
            let halo = data[14] as i32 as u32;
            let grid = data[15] as i32 as u32;
            let filter = data[18] as u32;
            let cover_lines = data[19] != 0.0;
            camera.grid(&mut map.instances, grid);
            let rects = doubles(env, &tiles)?;
            if rects.len() != env.get_array_length(&images)? as usize * 9 {
                return Err("Invalid tile batch".into());
            }
            if !cover_lines {
                map.tiles(&rects, filter)?;
            }
            camera.network(
                &mut map.instances,
                &map.network,
                data[16] as f32,
                data[17] as u32,
                map.route.is_empty().then_some(halo),
            );
            camera.circles(&mut map.instances, &doubles(env, &circles)?);
            // Street-only mode still shows transit where a tile has yet to load.
            if cover_lines {
                map.tiles(&rects, filter)?;
            }
            camera.route(&mut map.instances, &map.route, halo, &data[20..]);
            let bytes = map.gpu.tile_bytes();
            let staging = unsafe { map.gpu.prepare(&map.instances, map.uploads.len()) }
                .map_err(|err| format!("Vulkan upload: {err:?}"))?;
            for (upload, target) in map.uploads.iter().zip(staging.chunks_exact_mut(bytes)) {
                let image = env.get_object_array_element(&images, upload.index as i32)?;
                let image = env.auto_local(image);
                copy_tile(env, &image, target)?;
            }
            unsafe { map.gpu.draw(&camera, paper, &map.instances, &map.uploads) }
                .map_err(|err| format!("Vulkan presentation: {err:?}"))?;
            Ok(())
        })
    });
}

#[no_mangle]
pub extern "system" fn Java_org_fangcun_map_NativeMap_close(_: JNIEnv, _: JObject) {
    MAP.set(None);
}

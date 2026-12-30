//! World space stays in f64. Only the visible portion of each stroke reaches the GPU.
use std::ops::Range;

type Point = [f64; 2];

#[repr(C)]
#[derive(Clone, Copy, Debug)]
pub struct Instance {
    pub ends: [f32; 4],
    pub params: [f32; 4],
    pub color: u32,
    pub layer: i32,
}

impl Instance {
    fn stroke(a: Point, b: Point, radius: f32, color: u32) -> Self {
        Self {
            ends: [a[0] as f32, a[1] as f32, b[0] as f32, b[1] as f32],
            params: [radius, 0.0, 0.0, 0.0],
            color,
            layer: -1,
        }
    }

    pub fn tile(rect: &[f64], layer: usize, filter: u32) -> Self {
        Self {
            ends: std::array::from_fn(|i| rect[i] as f32),
            params: std::array::from_fn(|i| rect[i + 4] as f32),
            color: filter,
            layer: layer as i32,
        }
    }
}

#[derive(Clone, Copy)]
struct Bounds {
    min: Point,
    max: Point,
}

impl Bounds {
    fn intersects(&self, other: Self) -> bool {
        (0..2).all(|i| self.max[i] >= other.min[i] && self.min[i] <= other.max[i])
    }

    // Clip even when both vertices are off screen. This also keeps the shader's
    // dash arithmetic accurate on long legs at street zoom.
    fn clip(&self, a: Point, b: Point) -> Option<(f64, f64)> {
        let (mut lo, mut hi) = (0.0_f64, 1.0_f64);
        for i in 0..2 {
            let delta = b[i] - a[i];
            if delta == 0.0 {
                if a[i] < self.min[i] || a[i] > self.max[i] {
                    return None;
                }
                continue;
            }
            let start = (self.min[i] - a[i]) / delta;
            let end = (self.max[i] - a[i]) / delta;
            lo = lo.max(start.min(end));
            hi = hi.min(start.max(end));
            if lo > hi {
                return None;
            }
        }
        Some((lo, hi))
    }
}

struct Block {
    segments: Range<usize>,
    bounds: Bounds,
}

pub struct Line {
    points: Vec<Point>,
    lengths: Vec<f64>,
    blocks: Vec<Block>,
    color: u32,
    walking: bool,
}

impl Line {
    /// Each path starts with vertex count, ARGB and walking flag (MapLine.pack).
    pub fn decode(mut data: &[f64]) -> Result<Vec<Self>, &'static str> {
        let mut lines = Vec::new();
        while !data.is_empty() {
            if data.len() < 3
                || data[0].fract() != 0.0
                || data[0] < 1.0
                || data[0] > ((data.len() - 3) / 2) as f64
            {
                return Err("Invalid path length");
            }
            let count = data[0] as usize;
            let color = data[1] as i32 as u32;
            let walking = data[2] != 0.0;
            let end = 3 + 2 * count;
            let points: Vec<Point> = data[3..end].chunks_exact(2).map(|p| [p[0], p[1]]).collect();
            data = &data[end..];
            let mut lengths = vec![0.0; count];
            for (i, pair) in points.windows(2).enumerate() {
                let [x, y] = pair[0];
                lengths[i + 1] = lengths[i] + (pair[1][0] - x).hypot(pair[1][1] - y);
            }
            let mut blocks = Vec::new();
            for start in (0..count - 1).step_by(64) {
                let end = (start + 64).min(count - 1);
                let mut bounds = Bounds {
                    min: points[start],
                    max: points[start],
                };
                for p in &points[start + 1..=end] {
                    for (i, value) in p.iter().enumerate() {
                        bounds.min[i] = bounds.min[i].min(*value);
                        bounds.max[i] = bounds.max[i].max(*value);
                    }
                }
                blocks.push(Block {
                    segments: start..end,
                    bounds,
                });
            }
            lines.push(Line {
                points,
                lengths,
                blocks,
                color,
                walking,
            });
        }
        Ok(lines)
    }
}

pub struct Camera {
    center: Point,
    size: f64,
    origin: Point,
    axis: Point,
    bounds: Bounds,
    dp: f32,
    grid_step: f64,
}

impl Camera {
    // The visible bounds include space behind floating controls, even with rotation.
    pub fn new(data: &[f64]) -> Self {
        let padding = data[7] * 12.0 / data[2];
        Self {
            center: [data[0], data[1]],
            size: data[2],
            origin: [data[3], data[4]],
            axis: [data[5], data[6]],
            dp: data[7] as f32,
            grid_step: 2.0f64.powi(-2 - data[8].floor() as i32),
            bounds: Bounds {
                min: [data[9] - padding, data[10] - padding],
                max: [data[11] + padding, data[12] + padding],
            },
        }
    }

    pub fn transform(&self, width: u32, height: u32) -> [f32; 6] {
        [
            2.0 / width as f32,
            2.0 / height as f32,
            self.origin[0] as f32,
            self.origin[1] as f32,
            self.axis[0] as f32,
            self.axis[1] as f32,
        ]
    }

    fn pixel(&self, world: Point) -> Point {
        std::array::from_fn(|i| (world[i] - self.center[i]) * self.size + self.origin[i])
    }

    pub fn grid(&self, output: &mut Vec<Instance>, color: u32) {
        for axis in 0..2 {
            let first = (self.bounds.min[axis] / self.grid_step).ceil() as i32;
            let last = (self.bounds.max[axis] / self.grid_step).floor() as i32;
            for index in first..=last {
                let mut a = self.bounds.min;
                let mut b = self.bounds.max;
                a[axis] = f64::from(index) * self.grid_step;
                b[axis] = a[axis];
                output.push(Instance::stroke(
                    self.pixel(a),
                    self.pixel(b),
                    self.dp * 0.375,
                    color,
                ));
            }
        }
    }

    fn trace(&self, output: &mut Vec<Instance>, line: &Line, end: usize, style: Stroke) {
        let start = output.len();
        for block in &line.blocks {
            if block.segments.start >= end {
                break;
            }
            if !block.bounds.intersects(self.bounds) {
                continue;
            }
            for i in block.segments.start..block.segments.end.min(end) {
                let a = line.points[i];
                let b = line.points[i + 1];
                let Some((lo, hi)) = self.bounds.clip(a, b) else {
                    continue;
                };
                let pixel = |t: f64| self.pixel(std::array::from_fn(|k| a[k] + t * (b[k] - a[k])));
                let mut segment = Instance::stroke(
                    pixel(lo),
                    pixel(hi),
                    style.width * self.dp * 0.5,
                    style.color,
                );
                if style.dashed {
                    let along = line.lengths[i] + lo * (line.lengths[i + 1] - line.lengths[i]);
                    segment.params[1] = (along * self.size % (12.0 * f64::from(self.dp))) as f32;
                    segment.params[2] = self.dp;
                }
                output.push(segment);
            }
        }
        // Emit all the casings before the corresponding interiors to keep joins continuous.
        if let Some((color, extra)) = style.halo {
            let end = output.len();
            output.extend_from_within(start..end);
            for segment in &mut output[start..end] {
                segment.color = color;
                segment.params = [segment.params[0] + extra * self.dp * 0.5, 0.0, 0.0, 0.0];
            }
        }
    }

    pub fn network(
        &self,
        output: &mut Vec<Instance>,
        lines: &[Line],
        weight: f32,
        alpha: u32,
        halo: Option<u32>,
    ) {
        if weight <= 0.0 {
            return;
        }
        for line in lines {
            self.trace(
                output,
                line,
                usize::MAX,
                Stroke {
                    width: weight,
                    color: with_alpha(line.color, alpha),
                    dashed: false,
                    halo: halo.map(|color| (color, 1.8)),
                },
            );
        }
    }

    pub fn circles(&self, output: &mut Vec<Instance>, dots: &[f64]) {
        for dot in dots.chunks_exact(4) {
            let center = [dot[0], dot[1]];
            output.push(Instance::stroke(
                center,
                center,
                dot[2] as f32,
                dot[3] as i32 as u32,
            ));
        }
    }

    pub fn route(&self, output: &mut Vec<Instance>, lines: &[Line], halo: u32, progress: &[f64]) {
        for (i, line) in lines.iter().enumerate() {
            let active = progress[0] == i as f64;
            let dashed = line.walking && !active;
            self.trace(
                output,
                line,
                usize::MAX,
                Stroke {
                    width: if dashed { 4.0 } else { 5.5 },
                    color: line.color,
                    dashed,
                    halo: Some((with_alpha(halo, 232), 3.5)),
                },
            );
            if !active || progress[1] < 0.0 {
                continue;
            }
            let segment = progress[1] as usize;
            let Some(&a) = line.points.get(segment) else {
                continue;
            };
            let gray = 0xff909b9d;
            self.trace(
                output,
                line,
                segment,
                Stroke {
                    width: 5.5,
                    color: gray,
                    dashed: false,
                    halo: None,
                },
            );
            let b = [progress[2], progress[3]];
            if let Some((lo, hi)) = self.bounds.clip(a, b) {
                let pixel = |t: f64| self.pixel(std::array::from_fn(|k| a[k] + t * (b[k] - a[k])));
                output.push(Instance::stroke(pixel(lo), pixel(hi), 2.75 * self.dp, gray));
            }
        }
    }
}

struct Stroke {
    color: u32,
    width: f32,
    dashed: bool,
    halo: Option<(u32, f32)>,
}

fn with_alpha(color: u32, alpha: u32) -> u32 {
    (color & 0x00ffffff) | (alpha << 24)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn crossing_at_block_boundary_has_a_continuous_dash_and_partial_progress() {
        let mut path = vec![66.0, -1.0, 1.0];
        for _ in 0..65 {
            path.extend([0.0, 0.5]);
        }
        path.extend([1.0, 0.5]);
        let lines = Line::decode(&path).unwrap();
        let camera = Camera::new(&[
            0.5, 0.5, 1000.0, 100.0, 100.0, 1.0, 0.0, 1.0, 12.0, 0.4, 0.4, 0.6, 0.6,
        ]);
        let mut output = Vec::new();
        camera.route(&mut output, &lines, 0xffffffff, &[-1.0, -1.0, 0.0, 0.0]);
        assert_eq!(output.len(), 2);
        assert_eq!(output[1].ends, [-12.0, 100.0, 212.0, 100.0]);
        assert_eq!(output[1].params[1], 388.0 % 12.0);
        output.clear();
        camera.route(&mut output, &lines, 0xffffffff, &[0.0, 64.0, 0.5, 0.5]);
        assert_eq!(output.len(), 3);
        assert_eq!(output[2].ends, [-12.0, 100.0, 100.0, 100.0]);
        assert_eq!(output[2].color, 0xff909b9d);
    }
}

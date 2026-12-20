use std::io::{Cursor, Write};

use rusqlite::types::{Value as SqlValue, ValueRef};
use serde_json::Value;

use super::binary::{Reader, Writer};
use super::scene::*;
use super::{markup, unsupported, Result};

#[derive(Clone, Copy, Debug)]
pub(super) struct Transform {
    pub a: f64,
    pub b: f64,
    pub c: f64,
    pub d: f64,
    pub x: f64,
    pub y: f64,
}

impl Transform {
    pub fn is_identity(self) -> bool {
        [self.a - 1.0, self.b, self.c, self.d - 1.0, self.x, self.y]
            .iter()
            .all(|value| value.abs() <= 1e-12)
    }
    pub fn identity() -> Self {
        Self {
            a: 1.0,
            b: 0.0,
            c: 0.0,
            d: 1.0,
            x: 0.0,
            y: 0.0,
        }
    }
    pub fn translation(x: f64, y: f64) -> Self {
        Self {
            x,
            y,
            ..Self::identity()
        }
    }
    pub fn then(self, other: Self) -> Self {
        Self {
            a: self.a * other.a + self.c * other.b,
            b: self.b * other.a + self.d * other.b,
            c: self.a * other.c + self.c * other.d,
            d: self.b * other.c + self.d * other.d,
            x: self.a * other.x + self.c * other.y + self.x,
            y: self.b * other.x + self.d * other.y + self.y,
        }
    }
    pub fn map(self, x: f64, y: f64) -> (f64, f64) {
        (
            self.a * x + self.c * y + self.x,
            self.b * x + self.d * y + self.y,
        )
    }
    pub fn determinant(self) -> f64 {
        self.a * self.d - self.b * self.c
    }
    pub fn inverse_map(self, x: f64, y: f64) -> Result<(f64, f64)> {
        let det = self.determinant();
        if det.abs() < 1e-12 {
            return Err(unsupported("singular native image transform"));
        }
        let x = x - self.x;
        let y = y - self.y;
        Ok((
            (self.d * x - self.c * y) / det,
            (-self.b * x + self.a * y) / det,
        ))
    }
    pub fn from_payload(payload: &[u8]) -> Result<Self> {
        if payload.is_empty() {
            return Ok(Self::identity());
        }
        if payload.len() < 77 || payload[..4] != 0x50u32.to_be_bytes() {
            return Err(unsupported("native QTransform payload"));
        }
        let mut r = Reader::new(Cursor::new(payload))?;
        r.skip(5)?;
        let a = r.f64be()?;
        let b = r.f64be()?;
        let p = r.f64be()?;
        let c = r.f64be()?;
        let d = r.f64be()?;
        let q = r.f64be()?;
        let x = r.f64be()?;
        let y = r.f64be()?;
        let w = r.f64be()?;
        if p.abs() > 1e-12 || q.abs() > 1e-12 || (w - 1.0).abs() > 1e-12 {
            return Err(unsupported("projective native transform"));
        }
        Ok(Self { a, b, c, d, x, y })
    }
    pub fn payload(self) -> Result<Vec<u8>> {
        let mut bytes = Vec::new();
        bytes.u32be(0x50)?;
        bytes.u8(0)?;
        for value in [
            self.a, self.b, 0.0, self.c, self.d, 0.0, self.x, self.y, 1.0,
        ] {
            bytes.f64be(value)?;
        }
        Ok(bytes)
    }
    pub fn image(image: &Value, width: f64, height: f64) -> Self {
        let sx = number(&image["displaySize"], "width", width) * number(image, "scale", 1.0)
            / width
            * if flag(image, "flipX", false) {
                -1.0
            } else {
                1.0
            };
        let sy = number(&image["displaySize"], "height", height) * number(image, "scale", 1.0)
            / height
            * if flag(image, "flipY", false) {
                -1.0
            } else {
                1.0
            };
        let (sin, cos) = number(image, "rotationDegrees", 0.0).to_radians().sin_cos();
        Self {
            a: sx * cos,
            b: sx * sin,
            c: -sy * sin,
            d: sy * cos,
            x: number(&image["center"], "x", 0.0),
            y: number(&image["center"], "y", 0.0),
        }
    }
}

pub(super) fn payload(value: ValueRef<'_>) -> Result<Vec<u8>> {
    match value {
        ValueRef::Null => Ok(Vec::new()),
        ValueRef::Blob(bytes) => Ok(bytes.to_vec()),
        ValueRef::Text(bytes) => {
            let text = std::str::from_utf8(bytes).map_err(|_| "invalid SQLite Qt TEXT")?;
            text.chars()
                .map(|c| u8::try_from(c as u32).map_err(|_| unsupported("Qt TEXT outside Latin-1")))
                .collect()
        }
        _ => Err("invalid SQLite Qt value type".into()),
    }
}
pub(super) fn sql(bytes: Vec<u8>) -> SqlValue {
    SqlValue::Text(bytes.into_iter().map(char::from).collect())
}

pub(super) fn size_payload(width: f64, height: f64) -> Result<Vec<u8>> {
    let mut bytes = Vec::new();
    bytes.u32be(0x16)?;
    bytes.u8(0)?;
    bytes.f64be(width)?;
    bytes.f64be(height)?;
    bytes.u8(0)?;
    Ok(bytes)
}

fn user_type(name: &str) -> Result<Vec<u8>> {
    let mut bytes = Vec::new();
    bytes.u32be(0x400)?;
    bytes.u32be(0)?;
    bytes.u8((name.len() + 1) as u8)?;
    bytes.write_all(name.as_bytes())?;
    Ok(bytes)
}

pub(super) fn rectangle(width: f64, height: f64) -> Result<Vec<u8>> {
    let mut bytes = user_type("QPainterPath")?;
    bytes.u32be(0)?;
    bytes.u8(5)?;
    for (index, (x, y)) in [
        (-width / 2.0, -height / 2.0),
        (width / 2.0, -height / 2.0),
        (width / 2.0, height / 2.0),
        (-width / 2.0, height / 2.0),
        (-width / 2.0, -height / 2.0),
    ]
    .iter()
    .enumerate()
    {
        bytes.u32be(if index == 0 { 0 } else { 1 })?;
        bytes.f64be(*x)?;
        bytes.f64be(*y)?;
    }
    bytes.u32be(0)?;
    bytes.u32be(0)?;
    Ok(bytes)
}

pub(super) fn crop_from_path(
    bytes: &[u8],
    transform: Transform,
    width: f64,
    height: f64,
) -> Result<[f64; 4]> {
    if bytes.is_empty() {
        return Ok([0.0, 0.0, 1.0, 1.0]);
    }
    let kind = b"QPainterPath";
    let start = bytes
        .windows(kind.len())
        .position(|v| v == kind)
        .ok_or_else(|| unsupported("native image mask type"))?
        + kind.len()
        + 1;
    let mut r = Reader::new(Cursor::new(bytes))?;
    r.seek(start as u64)?;
    let count = r.u32be()?;
    if !(4..=5).contains(&count) {
        return Err(unsupported("nonrectangular native image mask"));
    }
    let mut points = Vec::new();
    for index in 0..count {
        let kind = r.u32be()?;
        if kind != if index == 0 { 0 } else { 1 } && !(index == 4 && kind == 0) {
            return Err(unsupported("curved native image mask"));
        }
        let (x, y) = transform.inverse_map(r.f64be()?, r.f64be()?)?;
        points.push((x / width, y / height));
    }
    let left = points.iter().map(|p| p.0).fold(f64::INFINITY, f64::min);
    let top = points.iter().map(|p| p.1).fold(f64::INFINITY, f64::min);
    let right = points.iter().map(|p| p.0).fold(f64::NEG_INFINITY, f64::max);
    let bottom = points.iter().map(|p| p.1).fold(f64::NEG_INFINITY, f64::max);
    let near = |a: f64, b: f64| (a - b).abs() <= 1e-6;
    if left < -1e-6
        || top < -1e-6
        || right > 1.0 + 1e-6
        || bottom > 1.0 + 1e-6
        || right <= left
        || bottom <= top
    {
        return Err(unsupported("native crop outside source image"));
    }
    let mut corners = std::collections::HashSet::new();
    for (x, y) in &points {
        if !(near(*x, left) || near(*x, right)) || !(near(*y, top) || near(*y, bottom)) {
            return Err(unsupported("nonrectangular native image mask"));
        }
    }
    for (x, y) in points.iter().take(4) {
        corners.insert((near(*x, right), near(*y, bottom)));
    }
    if corners.len() != 4
        || (count == 5 && (!near(points[0].0, points[4].0) || !near(points[0].1, points[4].1)))
    {
        return Err(unsupported("invalid rectangular native image mask"));
    }
    Ok([left.max(0.0), top.max(0.0), right.min(1.0), bottom.min(1.0)])
}

pub(super) fn sort_order(id: i64) -> Result<Vec<u8>> {
    let mut bytes = user_type("BigRational")?;
    for value in [0, 1, 0, 1, id.clamp(1, i32::MAX as i64) as u32, 1, 0, 1] {
        bytes.u32le(value)?;
    }
    bytes.u8(1)?;
    Ok(bytes)
}

pub(super) fn drawing(stroke: &Value) -> Result<Vec<u8>> {
    let paths = markup::polylines(stroke)?;
    let mut bytes = user_type("QList<GraphicsDrawItem::Stroke>")?;
    bytes.u32be(0)?;
    bytes.u8(paths.len() as u8)?;
    let color = argb(&stroke["color"], 0xffe53935);
    for points in paths {
        bytes.u8(0x64)?;
        bytes.u8(1)?;
        bytes.u16be(
            ((color >> 24) as f64 * number(stroke, "opacity", 1.0).clamp(0.0, 1.0) * 257.0).round()
                as u16,
        )?;
        for channel in [color >> 16 & 255, color >> 8 & 255, color & 255] {
            bytes.u16be((channel * 257) as u16)?;
        }
        bytes.u16be(0)?;
        bytes.f64be(number(stroke, "lineWidth", 4.0).max(1.0))?;
        bytes.u32be(points.len() as u32)?;
        for (index, (x, y)) in points.iter().enumerate() {
            bytes.u32be(if index == 0 { 0 } else { 1 })?;
            bytes.f64be(*x)?;
            bytes.f64be(*y)?;
        }
        bytes.f64be(0.0)?;
        let first = points.first().copied().unwrap_or((0.0, 0.0));
        bytes.f64be(first.0)?;
        bytes.f64be(first.1)?;
        bytes.u32be(0)?;
    }
    Ok(bytes)
}

use std::io::{Read, Seek, SeekFrom, Write};

use byteorder::{BigEndian, LittleEndian, ReadBytesExt, WriteBytesExt};

use super::{Error, Result};

pub(super) const MAX_METADATA: usize = 32 * 1024 * 1024;
pub(super) const MAX_ITEMS: usize = 100_000;

pub(super) struct Reader<R> {
    pub inner: R,
    pub length: u64,
}

impl<R: Read + Seek> Reader<R> {
    pub fn new(mut inner: R) -> Result<Self> {
        let position = inner.stream_position()?;
        let length = inner.seek(SeekFrom::End(0))?;
        inner.seek(SeekFrom::Start(position))?;
        Ok(Self { inner, length })
    }

    pub fn position(&mut self) -> Result<u64> {
        Ok(self.inner.stream_position()?)
    }

    pub fn seek(&mut self, position: u64) -> Result<()> {
        if position > self.length {
            return Err("truncated PUR region".into());
        }
        self.inner.seek(SeekFrom::Start(position))?;
        Ok(())
    }

    pub fn skip(&mut self, length: u64) -> Result<()> {
        let end = self
            .position()?
            .checked_add(length)
            .ok_or("PUR region overflow")?;
        self.seek(end)
    }

    pub fn remaining(&mut self) -> Result<u64> {
        Ok(self.length - self.position()?)
    }

    pub fn bytes(&mut self, length: usize) -> Result<Vec<u8>> {
        if length as u64 > self.remaining()? {
            return Err("truncated PUR data".into());
        }
        if length > MAX_METADATA {
            return Err("PUR metadata exceeds 32 MiB".into());
        }
        let mut data = vec![0; length];
        self.inner.read_exact(&mut data)?;
        Ok(data)
    }

    pub fn marker(&mut self, marker: &[u8]) -> Result<bool> {
        let position = self.position()?;
        if self.remaining()? < marker.len() as u64 {
            return Ok(false);
        }
        let matches = self.bytes(marker.len())? == marker;
        if !matches {
            self.seek(position)?;
        }
        Ok(matches)
    }

    pub fn u8(&mut self) -> Result<u8> {
        Ok(self.inner.read_u8()?)
    }
    pub fn boolean(&mut self) -> Result<bool> {
        match self.u8()? {
            0 => Ok(false),
            1 => Ok(true),
            _ => Err("invalid PUR boolean".into()),
        }
    }
    pub fn u16be(&mut self) -> Result<u16> {
        Ok(self.inner.read_u16::<BigEndian>()?)
    }
    pub fn u32be(&mut self) -> Result<u32> {
        Ok(self.inner.read_u32::<BigEndian>()?)
    }
    pub fn u64be(&mut self) -> Result<u64> {
        Ok(self.inner.read_u64::<BigEndian>()?)
    }
    pub fn u32le(&mut self) -> Result<u32> {
        Ok(self.inner.read_u32::<LittleEndian>()?)
    }
    pub fn i32le(&mut self) -> Result<i32> {
        Ok(self.inner.read_i32::<LittleEndian>()?)
    }
    pub fn u64le(&mut self) -> Result<u64> {
        Ok(self.inner.read_u64::<LittleEndian>()?)
    }
    pub fn f32le(&mut self) -> Result<f64> {
        finite(self.inner.read_f32::<LittleEndian>()? as f64)
    }
    pub fn f64be(&mut self) -> Result<f64> {
        finite(self.inner.read_f64::<BigEndian>()?)
    }
    pub fn count(&mut self, limit: usize) -> Result<usize> {
        let count = self.u32le()? as usize;
        if count > limit {
            return Err("invalid PUR item count".into());
        }
        Ok(count)
    }
    pub fn utf8(&mut self) -> Result<String> {
        let length = self.u32le()? as usize;
        String::from_utf8(self.bytes(length)?).map_err(|e| Error(e.to_string()))
    }
    pub fn utf16(&mut self) -> Result<String> {
        let length = self.u32be()?;
        if length == u32::MAX {
            return Ok(String::new());
        }
        if length % 2 != 0 {
            return Err("invalid UTF-16 byte count".into());
        }
        let bytes = self.bytes(length as usize)?;
        let units: Vec<_> = bytes
            .chunks_exact(2)
            .map(|b| u16::from_be_bytes([b[0], b[1]]))
            .collect();
        String::from_utf16(&units).map_err(|e| Error(e.to_string()))
    }
}

fn finite(value: f64) -> Result<f64> {
    if value.is_finite() {
        Ok(value)
    } else {
        Err("non-finite PUR geometry".into())
    }
}

pub(super) trait Writer: Write {
    fn u8(&mut self, value: u8) -> Result<()> {
        Ok(self.write_u8(value)?)
    }
    fn boolean(&mut self, value: bool) -> Result<()> {
        self.u8(u8::from(value))
    }
    fn u16be(&mut self, value: u16) -> Result<()> {
        Ok(self.write_u16::<BigEndian>(value)?)
    }
    fn u32be(&mut self, value: u32) -> Result<()> {
        Ok(self.write_u32::<BigEndian>(value)?)
    }
    fn u64be(&mut self, value: u64) -> Result<()> {
        Ok(self.write_u64::<BigEndian>(value)?)
    }
    fn u32le(&mut self, value: u32) -> Result<()> {
        Ok(self.write_u32::<LittleEndian>(value)?)
    }
    fn i32le(&mut self, value: i32) -> Result<()> {
        Ok(self.write_i32::<LittleEndian>(value)?)
    }
    fn u64le(&mut self, value: u64) -> Result<()> {
        Ok(self.write_u64::<LittleEndian>(value)?)
    }
    fn f32le(&mut self, value: f64) -> Result<()> {
        let value = value as f32;
        if !value.is_finite() {
            return Err("PUR value exceeds Float range".into());
        }
        Ok(self.write_f32::<LittleEndian>(value)?)
    }
    fn f64be(&mut self, value: f64) -> Result<()> {
        finite(value)?;
        Ok(self.write_f64::<BigEndian>(value)?)
    }
    fn utf8(&mut self, value: &str) -> Result<()> {
        if value.len() > MAX_METADATA {
            return Err("PUR string exceeds 32 MiB".into());
        }
        self.u32le(value.len() as u32)?;
        Ok(self.write_all(value.as_bytes())?)
    }
    fn utf16(&mut self, value: &str) -> Result<()> {
        let units: Vec<_> = value.encode_utf16().collect();
        if units.len() > MAX_METADATA / 2 {
            return Err("PUR string exceeds 32 MiB".into());
        }
        self.u32be((units.len() * 2) as u32)?;
        for unit in units {
            self.u16be(unit)?;
        }
        Ok(())
    }
}

impl<T: Write + ?Sized> Writer for T {}

pub(super) fn copy_region<R: Read + Seek, W: Write>(
    input: &mut R,
    output: &mut W,
    offset: u64,
    length: u64,
) -> Result<()> {
    input.seek(SeekFrom::Start(offset))?;
    let copied = std::io::copy(&mut input.take(length), output)?;
    if copied != length {
        return Err("source region truncated during copy".into());
    }
    Ok(())
}

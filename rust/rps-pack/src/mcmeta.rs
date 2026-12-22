//! pack.mcmeta 的格式区间解析与交集。

use serde_json::{Value, json};

use crate::error::{Result, err};

pub type Version = (i64, u32);

// 整数覆盖整个主版本，数组精确指定次版本。
fn bound(value: &Value, default_minor: u32) -> Option<Version> {
    match value {
        Value::Array(parts) if parts.len() == 2 => {
            Some((parts[0].as_i64()?, parts[1].as_u64()?.try_into().ok()?))
        }
        Value::String(text) => Some((text.trim().parse().ok()?, default_minor)),
        _ => Some((value.as_i64()?, default_minor)),
    }
}

pub fn encode((major, minor): Version, default_minor: u32) -> Value {
    if minor == default_minor {
        json!(major)
    } else {
        json!([major, minor])
    }
}

pub fn bounds(mcmeta: &Value, id: &str) -> Result<(Version, Version)> {
    let Some(pack) = mcmeta.get("pack").and_then(Value::as_object) else {
        return err(format!("来源 {id} 的 pack.mcmeta 缺少 pack 对象"));
    };
    let (low, high) = if pack.contains_key("min_format") || pack.contains_key("max_format") {
        let (Some(low), Some(high)) = (
            pack.get("min_format").and_then(|v| bound(v, 0)),
            pack.get("max_format").and_then(|v| bound(v, u32::MAX)),
        ) else {
            return err(format!("{id} pack.mcmeta min_format/max_format 无效"));
        };
        (low, high)
    } else if let Some(supported) = pack.get("supported_formats") {
        let (a, b) = match supported {
            Value::Number(_) => (supported, supported),
            Value::Array(items) if items.len() == 2 => (&items[0], &items[1]),
            _ => (&supported["min_inclusive"], &supported["max_inclusive"]),
        };
        let (Some(a), Some(b)) = (a.as_i64(), b.as_i64()) else {
            return err(format!(
                "{id} pack.mcmeta supported_formats 无效：{supported}"
            ));
        };
        ((a, 0), (b, u32::MAX))
    } else if let Some(format) = pack.get("pack_format").and_then(Value::as_i64) {
        ((format, 0), (format, u32::MAX))
    } else {
        return err(format!("来源 {id} 的 pack.mcmeta 缺少有效格式 pack_format"));
    };
    if low.0 <= 0 || low > high {
        return err(format!(
            "{id} pack.mcmeta 格式区间无效：{}..{}",
            encode(low, 0),
            encode(high, u32::MAX)
        ));
    }
    Ok((low, high))
}

/// 仅用于读取主版本，合包求交集使用完整边界。
pub fn interval(mcmeta: &Value, source_id: &str) -> Result<(i64, i64)> {
    let (low, high) = bounds(mcmeta, source_id)?;
    Ok((low.0, high.0))
}

pub fn check_target(meta: &Value, id: &str, target: i64) -> Result<()> {
    let (low, high) = bounds(meta, id)?;
    check_bounds(id, low, high, target)
}

pub(crate) fn check_bounds(id: &str, low: Version, high: Version, target: i64) -> Result<()> {
    if !(low.0..=high.0).contains(&target) {
        return err(format!(
            "{id} pack.mcmeta 格式 {}..{} 不覆盖目标 {target}",
            encode(low, 0),
            encode(high, u32::MAX)
        ));
    }
    Ok(())
}

//! pack.mcmeta 的格式区间解析与交集。

use serde_json::Value;

use crate::error::{Result, err};

/// 取一个来源声明的 supported_formats / pack_format，归一化成闭区间。
pub fn interval(mcmeta: &Value, source_id: &str) -> Result<(i64, i64)> {
    let pack = match mcmeta.get("pack").and_then(Value::as_object) {
        Some(pack) => pack,
        None => return err(format!("来源 {source_id} 的 pack.mcmeta 缺少 pack 对象")),
    };
    if let (Some(min), Some(max)) = (
        pack.get("min_format").and_then(parse_format),
        pack.get("max_format").and_then(parse_format),
    ) {
        return Ok((min.min(max), min.max(max)));
    }
    if let Some(supported) = pack.get("supported_formats") {
        return match parse_supported(supported) {
            Some(range) => Ok(range),
            None => err(format!(
                "来源 {source_id} 的 supported_formats 无法解析: {supported}"
            )),
        };
    }
    match pack.get("pack_format").and_then(Value::as_i64) {
        Some(format) => Ok((format, format)),
        None => err(format!(
            "来源 {source_id} 的 pack.mcmeta 同时缺少 pack_format 与 supported_formats"
        )),
    }
}

fn parse_format(value: &Value) -> Option<i64> {
    match value {
        Value::Number(number) => number.as_i64(),
        Value::Array(parts) if parts.len() == 2 && parts[1].is_u64() => parts[0].as_i64(),
        Value::String(text) => text.trim().parse().ok(),
        _ => None,
    }
}

fn parse_supported(value: &Value) -> Option<(i64, i64)> {
    match value {
        Value::Number(number) => number.as_i64().map(|format| (format, format)),
        Value::Array(items) => {
            let mut formats: Vec<i64> = items.iter().filter_map(Value::as_i64).collect();
            if formats.is_empty() {
                return None;
            }
            formats.sort_unstable();
            let last = *formats.last()?;
            Some((formats[0], last))
        }
        Value::Object(object) => {
            let low = object.get("min_inclusive").and_then(Value::as_i64)?;
            let high = object.get("max_inclusive").and_then(Value::as_i64)?;
            Some((low.min(high), low.max(high)))
        }
        _ => None,
    }
}

pub fn check_target(meta: &Value, id: &str, target: i64) -> Result<()> {
    let pack = &meta["pack"];
    if pack.get("min_format").is_some() || pack.get("max_format").is_some() {
        match (
            parse_format(&pack["min_format"]),
            parse_format(&pack["max_format"]),
        ) {
            (Some(low), Some(high)) if low > 0 && low <= high => {}
            _ => return err(format!("{id} pack.mcmeta min_format/max_format 无效")),
        }
    } else if let Some(supported) = pack.get("supported_formats") {
        let valid = match supported {
            Value::Number(n) => n.is_u64(),
            Value::Array(items) => {
                matches!(&items[..], [a, b] if a.is_u64() && b.is_u64() && a.as_u64() <= b.as_u64())
            }
            Value::Object(_) => {
                matches!((supported["min_inclusive"].as_u64(), supported["max_inclusive"].as_u64()), (Some(a), Some(b)) if a <= b)
            }
            _ => false,
        };
        if !valid {
            return err(format!(
                "{id} pack.mcmeta supported_formats 无效：{supported}"
            ));
        }
    }
    let (low, high) = interval(meta, id)?;
    if !(low..=high).contains(&target) {
        return err(format!(
            "{id} pack.mcmeta 格式 {low}..{high} 不覆盖目标 {target}"
        ));
    }
    Ok(())
}

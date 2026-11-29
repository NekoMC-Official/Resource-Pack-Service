//! 自写 zip writer 的契约：可读回、时间戳归一、字节确定、zip64 目录。

use std::fs::File;
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::PathBuf;

use rps_pack::writer::ZipArchiveWriter;
use sha1::{Digest, Sha1};
use zip::{CompressionMethod, ZipArchive, ZipWriter};

fn work(name: &str) -> PathBuf {
    let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("target")
        .join("test-work")
        .join(name);
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("创建测试目录");
    dir
}

#[test]
fn roundtrip_reads_back_contents_with_default_timestamp() {
    let dir = work("writer-roundtrip");
    let path = dir.join("out.zip");
    let text = b"hello writer hello writer hello writer".repeat(64);
    let mut writer = ZipArchiveWriter::create(&path, 6).expect("创建写入器");
    writer
        .add_deflated("assets/demo/hello.txt", &text)
        .expect("写 deflate 条目");
    writer
        .add_stored("assets/demo/raw.bin", &[0, 1, 2, 3, 4, 5])
        .expect("写 store 条目");
    writer.finish().expect("收尾");

    let mut archive =
        ZipArchive::new(std::fs::File::open(&path).expect("打开产物")).expect("解析产物");
    assert_eq!(archive.len(), 2);

    {
        let mut entry = archive.by_index(0).expect("读第一条");
        assert_eq!(
            entry.name().expect("名称").as_ref(),
            "assets/demo/hello.txt"
        );
        assert_eq!(entry.compression(), zip::CompressionMethod::Deflated);
        assert_eq!(entry.last_modified(), Some(zip::DateTime::default()));
        let mut read = Vec::new();
        entry.read_to_end(&mut read).expect("读内容");
        assert_eq!(read, text);
    }
    {
        let mut entry = archive.by_index(1).expect("读第二条");
        assert_eq!(entry.name().expect("名称").as_ref(), "assets/demo/raw.bin");
        assert_eq!(entry.compression(), zip::CompressionMethod::Stored);
        assert_eq!(entry.last_modified(), Some(zip::DateTime::default()));
        let mut read = Vec::new();
        entry.read_to_end(&mut read).expect("读内容");
        assert_eq!(read, vec![0, 1, 2, 3, 4, 5]);
    }
}

#[test]
fn non_ascii_names_roundtrip() {
    let dir = work("writer-unicode");
    let path = dir.join("out.zip");
    let mut writer = ZipArchiveWriter::create(&path, 6).expect("创建写入器");
    writer
        .add_deflated("assets/nekomc/说明.txt", "中文内容".as_bytes())
        .expect("写中文名条目");
    writer.finish().expect("收尾");

    let mut archive =
        ZipArchive::new(std::fs::File::open(&path).expect("打开产物")).expect("解析产物");
    let mut entry = archive.by_index(0).expect("读条目");
    assert_eq!(
        entry.name().expect("名称").as_ref(),
        "assets/nekomc/说明.txt"
    );
    let mut text = String::new();
    entry.read_to_string(&mut text).expect("读内容");
    assert_eq!(text, "中文内容");
}

#[test]
fn same_input_produces_identical_bytes() {
    let dir = work("writer-deterministic");
    for name in ["a.zip", "b.zip"] {
        let mut writer = ZipArchiveWriter::create(&dir.join(name), 6).expect("创建写入器");
        writer
            .add_deflated("x.txt", &[7u8; 1024])
            .expect("写 deflate 条目");
        writer
            .add_stored("y.bin", &[9u8; 32])
            .expect("写 store 条目");
        writer.finish().expect("收尾");
    }
    let a = std::fs::read(dir.join("a.zip")).expect("读 a");
    let b = std::fs::read(dir.join("b.zip")).expect("读 b");
    assert_eq!(a, b);
}

#[test]
fn writes_zip64_directory_for_many_entries() {
    let dir = work("writer-zip64");
    let path = dir.join("many.zip");
    let mut writer = ZipArchiveWriter::create(&path, 6).expect("创建写入器");
    const COUNT: usize = 70_000;
    for index in 0..COUNT {
        writer
            .add_stored(&format!("f/{index:06}"), &[])
            .expect("写空条目");
    }
    writer.finish().expect("收尾");

    let mut archive =
        ZipArchive::new(std::fs::File::open(&path).expect("打开产物")).expect("解析产物");
    assert_eq!(archive.len(), COUNT);
    assert_eq!(
        archive
            .by_index(0)
            .expect("首条")
            .name()
            .expect("名称")
            .as_ref(),
        "f/000000"
    );
    assert_eq!(
        archive
            .by_index(COUNT - 1)
            .expect("末条")
            .name()
            .expect("名称")
            .as_ref(),
        "f/069999"
    );
}

/// finish() 报告的 sha1/bytes 必须与磁盘上的产物完全一致。
#[test]
fn finish_reports_real_sha1_and_size() {
    let dir = work("writer-sha1");
    let path = dir.join("out.zip");
    let mut writer = ZipArchiveWriter::create(&path, 6).expect("创建写入器");
    writer
        .add_deflated("a.txt", b"content-a content-a")
        .expect("写 deflate");
    writer.add_stored("b.bin", b"content-b").expect("写 store");
    let stats = writer.finish().expect("收尾");

    let bytes = std::fs::read(&path).expect("读取产物");
    let mut hasher = Sha1::new();
    hasher.update(&bytes);
    let actual = hasher
        .finalize()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect::<String>();
    assert_eq!(stats.sha1, actual);
    assert_eq!(stats.bytes, bytes.len() as u64);
}

/// 单个大条目跨多个哈希块时，报告摘要仍与磁盘文件一致。
#[test]
fn large_entry_crosses_hash_blocks_and_keeps_sha1() {
    let dir = work("writer-hash-blocks");
    let path = dir.join("out.zip");
    let payload: Vec<u8> = (0..(3 * 1024 * 1024 + 7))
        .map(|index| (index % 251) as u8)
        .collect();
    let mut writer = ZipArchiveWriter::create(&path, 6).expect("创建写入器");
    writer
        .add_stored("assets/demo/large.bin", &payload)
        .expect("写大条目");
    let stats = writer.finish().expect("收尾");

    let bytes = std::fs::read(&path).expect("读取产物");
    let mut hasher = Sha1::new();
    hasher.update(&bytes);
    let actual = hasher
        .finalize()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect::<String>();
    assert_eq!(stats.sha1, actual);

    let mut archive = ZipArchive::new(File::open(&path).expect("打开产物")).expect("解析产物");
    let mut entry = archive.by_index(0).expect("读条目");
    let mut read = Vec::new();
    entry.read_to_end(&mut read).expect("读内容");
    assert_eq!(read, payload);
}

/// 直拷路径（add_raw）同样参与整包 SHA-1，且内容可原样读回。
#[test]
fn add_raw_participates_in_sha1_and_round_trips() {
    let dir = work("writer-raw");
    let source = dir.join("source.zip");
    {
        let mut zip = ZipWriter::new(File::create(&source).expect("建来源"));
        let options =
            zip::write::SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
        zip.start_file("assets/raw.txt", options)
            .expect("写来源条目");
        zip.write_all(b"raw content from source").expect("写内容");
        zip.finish().expect("收尾来源");
    }

    let (name, crc, compressed, size, offset) = {
        let mut archive =
            ZipArchive::new(File::open(&source).expect("打开来源")).expect("解析来源");
        let entry = archive.by_index(0).expect("首条");
        (
            entry.name().expect("名称").to_string(),
            entry.crc32(),
            entry.compressed_size(),
            entry.size(),
            entry.data_start().expect("数据偏移"),
        )
    };

    let path = dir.join("out.zip");
    let mut writer = ZipArchiveWriter::create(&path, 6).expect("创建写入器");
    let mut data = File::open(&source).expect("打开来源");
    data.seek(SeekFrom::Start(offset)).expect("定位数据");
    writer
        .add_raw(&name, crc, compressed, size, 0, &mut data)
        .expect("直拷条目");
    let stats = writer.finish().expect("收尾");

    let bytes = std::fs::read(&path).expect("读取产物");
    let mut hasher = Sha1::new();
    hasher.update(&bytes);
    let actual = hasher
        .finalize()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect::<String>();
    assert_eq!(stats.sha1, actual);
    assert_eq!(stats.bytes, bytes.len() as u64);
    assert_eq!(stats.raw_copied, 1);

    let mut archive = ZipArchive::new(File::open(&path).expect("打开产物")).expect("解析产物");
    let mut entry = archive.by_index(0).expect("首条");
    assert_eq!(entry.compression(), CompressionMethod::Stored);
    let mut read = Vec::new();
    entry.read_to_end(&mut read).expect("读内容");
    assert_eq!(read, b"raw content from source");
}

/// 直拷大条目跨 1 MiB 哈希块的每个边界（块前一字节、整块、块后一字节、三块）。
#[test]
fn raw_copies_cross_hash_blocks_at_exact_boundaries() {
    let dir = work("writer-raw-blocks");
    let source = dir.join("source.zip");
    let sizes = [1_048_575usize, 1_048_576, 1_048_577, 3 * 1_048_576];
    let mut payloads = Vec::new();
    {
        let mut zip = ZipWriter::new(File::create(&source).expect("建来源"));
        let options =
            zip::write::SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
        for (index, size) in sizes.iter().enumerate() {
            let payload: Vec<u8> = (0..*size)
                .map(|offset| ((offset + index) % 251) as u8)
                .collect();
            zip.start_file(format!("assets/raw/{index}.bin"), options)
                .expect("写来源条目");
            zip.write_all(&payload).expect("写内容");
            payloads.push(payload);
        }
        zip.finish().expect("收尾来源");
    }

    let path = dir.join("out.zip");
    let mut writer = ZipArchiveWriter::create(&path, 6).expect("创建写入器");
    {
        let mut archive =
            ZipArchive::new(File::open(&source).expect("打开来源")).expect("解析来源");
        for index in 0..sizes.len() {
            let (name, crc, compressed, size, offset) = {
                let entry = archive.by_index(index).expect("来源条目");
                (
                    entry.name().expect("名称").to_string(),
                    entry.crc32(),
                    entry.compressed_size(),
                    entry.size(),
                    entry.data_start().expect("数据偏移"),
                )
            };
            let mut data = File::open(&source).expect("打开来源");
            data.seek(SeekFrom::Start(offset)).expect("定位数据");
            writer
                .add_raw(&name, crc, compressed, size, 0, &mut data)
                .expect("直拷条目");
        }
    }
    let stats = writer.finish().expect("收尾");
    assert_eq!(stats.raw_copied, sizes.len());

    let bytes = std::fs::read(&path).expect("读取产物");
    let mut hasher = Sha1::new();
    hasher.update(&bytes);
    let actual = hasher
        .finalize()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect::<String>();
    assert_eq!(stats.sha1, actual);
    assert_eq!(stats.bytes, bytes.len() as u64);

    let mut archive = ZipArchive::new(File::open(&path).expect("打开产物")).expect("解析产物");
    for (index, payload) in payloads.iter().enumerate() {
        let mut entry = archive.by_index(index).expect("产物条目");
        let mut read = Vec::new();
        entry.read_to_end(&mut read).expect("读内容");
        assert_eq!(read.len(), payload.len(), "第 {index} 条长度");
        assert_eq!(&read, payload, "第 {index} 条内容");
    }
}

#[test]
fn zip64_directory_starts_at_65535_entries() {
    for (count, expect_zip64) in [(65_534usize, false), (65_535, true)] {
        let dir = work(&format!("writer-zip64-{count}"));
        let path = dir.join("out.zip");
        let mut writer = ZipArchiveWriter::create(&path, 6).expect("创建写入器");
        for index in 0..count {
            writer
                .add_stored(&format!("assets/demo/{index}.bin"), b"x")
                .expect("写条目");
        }
        writer.finish().expect("收尾");
        let bytes = std::fs::read(&path).expect("读产物");
        let has_eocd64 = bytes
            .windows(4)
            .any(|window| window == [0x50, 0x4b, 0x06, 0x06]);
        assert_eq!(has_eocd64, expect_zip64, "{count} 条目时的 zip64 判定");
    }
}

#[test]
fn stored_crc_mismatch_is_rejected() {
    let dir = work("writer-crc");
    let path = dir.join("out.zip");
    let data = b"crc check payload".repeat(32);
    let mut writer = ZipArchiveWriter::create(&path, 6).expect("创建写入器");
    let mut cursor = std::io::Cursor::new(data.clone());
    let error = writer
        .add_raw(
            "assets/demo/bad.bin",
            0,
            data.len() as u64,
            data.len() as u64,
            0,
            &mut cursor,
        )
        .expect_err("CRC 不符应失败");
    assert!(format!("{error}").contains("CRC-32 不符"), "{error}");
}


#[test]
fn protection_hides_local_names_and_keeps_central_directory() {
    let dir = work("writer-protect");
    let names = ["assets/demo/a.txt", "assets/demo/b.bin"];
    let payload_a = b"alpha".repeat(40);
    let payload_b = vec![9u8; 300];

    let mut plain_path = dir.join("plain.zip");
    let plain_sha1 = {
        let mut writer = ZipArchiveWriter::create(&plain_path, 6).expect("create plain");
        writer.add_deflated(names[0], &payload_a).expect("plain a");
        writer.add_stored(names[1], &payload_b).expect("plain b");
        writer.finish().expect("finish plain").sha1
    };
    let plain = std::fs::read(&plain_path).expect("read plain");

    let mut protected_path = dir.join("protected.zip");
    let protected_sha1 = {
        let mut writer = ZipArchiveWriter::create(&protected_path, 6)
            .expect("create protected")
            .with_protection("unit-salt")
            .expect("enable protection");
        writer.add_deflated(names[0], &payload_a).expect("protected a");
        writer.add_stored(names[1], &payload_b).expect("protected b");
        writer.finish().expect("finish protected").sha1
    };
    let protected = std::fs::read(&protected_path).expect("read protected");

    assert_eq!(plain_sha1, sha1_of(&plain));
    assert_eq!(protected_sha1, sha1_of(&protected));
    assert_eq!(protected.len(), plain.len() + 30, "prefix only adds 30 bytes");
    assert!(protected.starts_with(b"PK\x05\x06"), "fake EOCD prefix");

    let eocd = &protected[protected.len() - 22..];
    assert_eq!(&eocd[0..4], b"PK\x05\x06");
    assert_eq!(&eocd[4..6], &[0xFF, 0xFF], "EOCD disk number is faked");
    assert_eq!(&eocd[6..8], &[0xFF, 0xFF], "EOCD cd start disk is faked");

    let cd_offset = u32::from_le_bytes(eocd[16..20].try_into().unwrap()) as usize;
    assert!(
        protected[cd_offset..].windows(names[0].len()).any(|w| w == names[0].as_bytes()),
        "central directory keeps the real name"
    );

    let local_len = u16::from_le_bytes(protected[56..58].try_into().unwrap()) as usize;
    let local_name = &protected[60..60 + local_len];
    assert_eq!(local_name.len(), names[0].len(), "local name keeps its length");
    assert_ne!(local_name, names[0].as_bytes(), "local name is scrambled");
    assert_eq!(
        local_name,
        scrambled(names[0], "unit-salt").as_bytes(),
        "local name is the salted digest"
    );

    // zip crate refuses multi-disk archives, so parse the central directory by hand.
    let mut cursor = cd_offset;
    let mut central_names: Vec<String> = Vec::new();
    for _ in 0..2 {
        assert_eq!(&protected[cursor..cursor + 4], b"PK\x01\x02");
        let method = u16::from_le_bytes(protected[cursor + 10..cursor + 12].try_into().unwrap());
        let compressed = u32::from_le_bytes(protected[cursor + 20..cursor + 24].try_into().unwrap()) as usize;
        let name_len =
            u16::from_le_bytes(protected[cursor + 28..cursor + 30].try_into().unwrap()) as usize;
        let extra_len =
            u16::from_le_bytes(protected[cursor + 30..cursor + 32].try_into().unwrap()) as usize;
        let comment_len =
            u16::from_le_bytes(protected[cursor + 32..cursor + 34].try_into().unwrap()) as usize;
        let local_offset =
            u32::from_le_bytes(protected[cursor + 42..cursor + 46].try_into().unwrap()) as usize;
        central_names.push(
            String::from_utf8(protected[cursor + 46..cursor + 46 + name_len].to_vec()).expect("name"),
        );
        if central_names.len() == 1 {
            let local_name_len =
                u16::from_le_bytes(protected[local_offset + 26..local_offset + 28].try_into().unwrap())
                    as usize;
            let local_extra_len =
                u16::from_le_bytes(protected[local_offset + 28..local_offset + 30].try_into().unwrap())
                    as usize;
            let data_start = local_offset + 30 + local_name_len + local_extra_len;
            let raw = &protected[data_start..data_start + compressed];
            let mut read = Vec::new();
            if method == 8 {
                flate2::read::DeflateDecoder::new(raw)
                    .read_to_end(&mut read)
                    .expect("inflate central entry");
            } else {
                read.extend_from_slice(raw);
            }
            assert_eq!(read, payload_a, "data at the central offset matches");
        }
        cursor += 46 + name_len + extra_len + comment_len;
    }
    assert_eq!(central_names, names, "central directory names are unchanged");

    let mut again_path = dir.join("protected-again.zip");
    {
        let mut writer = ZipArchiveWriter::create(&again_path, 6)
            .expect("create again")
            .with_protection("unit-salt")
            .expect("enable protection again");
        writer.add_deflated(names[0], &payload_a).expect("again a");
        writer.add_stored(names[1], &payload_b).expect("again b");
        writer.finish().expect("finish again");
    }
    let again = std::fs::read(&again_path).expect("read again");
    assert_eq!(again, protected, "same salt and input give the same bytes");
}

fn scrambled(name: &str, salt: &str) -> String {
    let mut hasher = Sha1::new();
    hasher.update(salt.as_bytes());
    hasher.update([0u8]);
    hasher.update(name.as_bytes());
    let hex = hex_digest(&hasher.finalize()).to_uppercase();
    let mut out = String::new();
    while out.len() < name.len() {
        out.push_str(&hex);
    }
    out.truncate(name.len());
    out
}

fn sha1_of(bytes: &[u8]) -> String {
    let mut hasher = Sha1::new();
    hasher.update(bytes);
    hex_digest(&hasher.finalize())
}

fn hex_digest(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        out.push_str(&format!("{:02x}", byte));
    }
    out
}

#[test]
fn protection_scrambles_non_ascii_names_without_changing_lengths() {
    let dir = work("writer-protect-utf8");
    let name = "assets/demo/名字.txt";
    let path = dir.join("utf8.zip");
    let mut writer = ZipArchiveWriter::create(&path, 6)
        .expect("create")
        .with_protection("盐")
        .expect("protect");
    writer.add_stored(name, b"x").expect("add");
    writer.finish().expect("finish");

    let bytes = std::fs::read(&path).expect("read");
    let local_len = u16::from_le_bytes(bytes[56..58].try_into().unwrap()) as usize;
    let local = &bytes[60..60 + local_len];
    assert_eq!(local.len(), name.len(), "utf-8 name keeps byte length");
    assert_eq!(local, scrambled(name, "盐").as_bytes());
}

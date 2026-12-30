//! 图标来源和暂存文件共用同一套句柄边界。
use std::fs::File;
use std::io::{self, Cursor, Error, ErrorKind::InvalidData, Read};
use std::path::{Component, Path};

const LIMIT: u64 = 1 << 20;

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Status {
    None,
    Applied,
    Invalid,
    IoError,
}

pub fn read(root: &Path, path: &Path) -> io::Result<Vec<u8>> {
    if path.components().any(|c| c == Component::ParentDir) {
        return Err(Error::new(InvalidData, "图标路径不能包含 .."));
    }
    let real_root = root.canonicalize()?;
    let relative = if !path.is_absolute() {
        path
    } else if let Ok(relative) = path
        .strip_prefix(root)
        .or_else(|_| path.strip_prefix(&real_root))
    {
        relative
    } else {
        // 只解析到首次匹配的根，保留其下的原始路径段供逐级无跟随打开。
        let mut prefix = std::path::PathBuf::new();
        let mut parts = path.components();
        loop {
            let part = parts
                .next()
                .ok_or_else(|| Error::new(InvalidData, "路径超出根目录"))?;
            prefix.push(part);
            if parts.as_path().as_os_str().is_empty() {
                return Err(Error::new(InvalidData, "路径超出根目录"));
            }
            if prefix.is_absolute() && prefix.canonicalize().is_ok_and(|dir| dir == real_root) {
                break parts.as_path();
            }
        }
    };
    if relative.file_name().is_none()
        || relative
            .components()
            .any(|c| !matches!(c, Component::Normal(_) | Component::CurDir))
    {
        return Err(Error::new(InvalidData, "图标路径无效或包含 .."));
    }
    let file = open(&real_root, relative.strip_prefix(".").unwrap_or(relative))?;
    let meta = file.metadata()?;
    if !meta.is_file() {
        return Err(Error::new(InvalidData, "必须是普通文件"));
    }
    let mut bytes = Vec::new();
    file.take(LIMIT + 1).read_to_end(&mut bytes)?;
    if bytes.len() as u64 != meta.len().min(LIMIT + 1) {
        return Err(Error::new(InvalidData, "读取期间图标大小变化"));
    }
    Ok(bytes)
}

#[cfg(unix)]
fn open(root: &Path, relative: &Path) -> io::Result<File> {
    use std::ffi::CString;
    use std::os::unix::ffi::OsStrExt;
    use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
    use std::os::unix::io::{AsRawFd, FromRawFd};
    let mut dir = File::options()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW)
        .open(root)?;
    let mut parts = relative.iter().peekable();
    while let Some(part) = parts.next() {
        let name = CString::new(part.as_bytes())?;
        let last = parts.peek().is_none();
        let flags = libc::O_RDONLY
            | libc::O_NOFOLLOW
            | libc::O_CLOEXEC
            | if last {
                libc::O_NONBLOCK | libc::O_NOCTTY
            } else {
                libc::O_DIRECTORY
            };
        // SAFETY: dir 在调用期间存活，name 以 NUL 结尾，返回的新描述符只交给 File 一次。
        let fd = unsafe { libc::openat(dir.as_raw_fd(), name.as_ptr(), flags) };
        if fd < 0 {
            return Err(Error::last_os_error());
        }
        let file = unsafe { File::from_raw_fd(fd) };
        if last {
            let actual = file.metadata()?;
            let mut expected = std::mem::MaybeUninit::<libc::stat>::uninit();
            // SAFETY: 只在 fstatat 成功写满 stat 后读取，末段不跟随链接。
            if unsafe {
                libc::fstatat(
                    dir.as_raw_fd(),
                    name.as_ptr(),
                    expected.as_mut_ptr(),
                    libc::AT_SYMLINK_NOFOLLOW,
                )
            } != 0
            {
                return Err(Error::last_os_error());
            }
            let expected = unsafe { expected.assume_init() };
            if !actual.is_file()
                || actual.dev() != expected.st_dev as u64
                || actual.ino() != expected.st_ino as u64
            {
                return Err(Error::new(InvalidData, "图标不是普通文件或已被替换"));
            }
            return Ok(file);
        }
        dir = file;
    }
    Err(Error::new(InvalidData, "缺少图标文件名"))
}

#[cfg(windows)]
fn open(root: &Path, relative: &Path) -> io::Result<File> {
    use std::ffi::OsString;
    use std::os::windows::{
        ffi::OsStringExt,
        fs::{MetadataExt, OpenOptionsExt},
        io::AsRawHandle,
    };
    use std::path::PathBuf;
    use windows_sys::Win32::Storage::FileSystem::*;

    fn final_path(file: &File) -> io::Result<PathBuf> {
        let mut buf = vec![0u16; 32768];
        // SAFETY: 句柄和可写缓冲区在整个调用期间有效。
        let size = unsafe {
            GetFinalPathNameByHandleW(file.as_raw_handle(), buf.as_mut_ptr(), buf.len() as u32, 0)
        } as usize;
        if size == 0 || size >= buf.len() {
            return Err(Error::last_os_error());
        }
        Ok(OsString::from_wide(&buf[..size]).into())
    }

    // 逐层持有禁止删除和改写的目录句柄，防止已检查的目录被换成联接。
    let mut parents = Vec::new();
    let mut path = root.to_path_buf();
    let mut parts = relative.iter().peekable();
    loop {
        let last = parts.peek().is_none();
        let mut options = File::options();
        options
            .read(true)
            .share_mode(FILE_SHARE_READ)
            .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_BACKUP_SEMANTICS);
        if !last {
            options.access_mode(FILE_READ_ATTRIBUTES);
        }
        let file = options.open(&path)?;
        let meta = file.metadata()?;
        if meta.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0 || (!last && !meta.is_dir()) {
            return Err(Error::new(InvalidData, "路径包含重解析点或非法目录"));
        }
        let actual = final_path(&file)?;
        // 比较操作系统返回的真实父目录，文件名大小写和短名称交给文件系统解析。
        if (parents.is_empty() && actual != root)
            || (!parents.is_empty() && actual.parent() != path.parent())
        {
            return Err(Error::new(InvalidData, "句柄路径与图标路径不符"));
        }
        if last {
            let mut info = BY_HANDLE_FILE_INFORMATION::default();
            // SAFETY: info 与句柄的生命周期覆盖本次调用。
            if unsafe { GetFileInformationByHandle(file.as_raw_handle(), &mut info) } == 0 {
                return Err(Error::last_os_error());
            }
            if !meta.is_file() || (info.nFileIndexHigh == 0 && info.nFileIndexLow == 0) {
                return Err(Error::new(InvalidData, "无法确认常规文件标识"));
            }
            return Ok(file);
        }
        parents.push(file);
        let part = parts.next().unwrap();
        if part.to_string_lossy().contains(':') {
            return Err(Error::new(InvalidData, "不允许备用数据流"));
        }
        path = actual.join(part);
    }
}

pub fn validate(bytes: &[u8]) -> io::Result<()> {
    if bytes.is_empty() || bytes.len() as u64 > LIMIT {
        return Err(Error::new(InvalidData, "文件须非空且不超过 1 MiB"));
    }
    let mut input = Cursor::new(bytes);
    let mut options = png::DecodeOptions::default();
    options.set_ignore_checksums(false);
    options.set_skip_ancillary_crc_failures(false);
    options.set_ignore_text_chunk(true);
    options.set_ignore_iccp_chunk(true);
    let mut decoder = png::Decoder::new_with_options(&mut input, options);
    decoder.set_limits(png::Limits { bytes: 4 << 20 });
    let header = decoder.read_header_info()?;
    if header.width != header.height || !(1..=512).contains(&header.width) {
        return Err(Error::new(InvalidData, "PNG 必须为 1 至 512 像素的正方形"));
    }
    let mut reader = decoder.read_info()?;
    let size = reader
        .output_buffer_size()
        .ok_or_else(|| Error::new(InvalidData, "PNG 尺寸无效"))?;
    reader.next_frame(&mut vec![0; size])?;
    reader.finish()?;
    if input.position() != bytes.len() as u64 {
        return Err(Error::new(InvalidData, "PNG 的 IEND 后包含额外数据"));
    }
    Ok(())
}

//! rps-pack：把多个资源包合成一个（CLI 入口）。
//!
//! 成功：exit 0，stdout 一行 JSON 报告；失败：exit 2，stdout 一行 ok:false，诊断写 stderr。

use std::io::{Read, Write};
use std::path::Path;
use std::path::PathBuf;
use std::sync::mpsc::{RecvTimeoutError, sync_channel};
use std::time::Duration;

use rps_pack::model::Request;

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    match args.first().map(String::as_str) {
        Some("--version") | Some("version") => {
            println!("rps-pack {}", env!("CARGO_PKG_VERSION"));
        }
        Some("merge") => run_merge(&args),
        Some("serve") => run_serve(&args),
        Some("icon-snapshot") if args.len() == 3 => {
            // 直接打开根目录句柄，不通过切换工作目录跟随被替换的链接。
            match rps_pack::icon::read(Path::new(&args[1]), Path::new(&args[2])) {
                Ok(bytes) => {
                    if std::io::stdout().write_all(&bytes).is_err() {
                        std::process::exit(2);
                    }
                }
                Err(error) => {
                    println!("{error}");
                    std::process::exit(2);
                }
            }
        }
        _ => {
            eprintln!("用法: rps-pack merge --request - --output <path> [--pack-icon <path>]");
            std::process::exit(64);
        }
    }
}

fn run_merge(args: &[String]) {
    let request_arg = flag(args, "--request").unwrap_or_else(|| "-".to_string());
    let output = match flag(args, "--output") {
        Some(value) if !value.trim().is_empty() => PathBuf::from(value),
        _ => fail("缺少 --output"),
    };

    let input = if request_arg == "-" {
        let mut buffer = String::new();
        if std::io::stdin().read_to_string(&mut buffer).is_err() {
            fail("读取 stdin 失败");
        }
        buffer
    } else {
        match std::fs::read_to_string(&request_arg) {
            Ok(text) => text,
            Err(error) => fail(&format!("读取请求文件失败 {request_arg}: {error}")),
        }
    };

    let mut request: Request = match serde_json::from_str(&input) {
        Ok(request) => request,
        Err(error) => fail(&format!("请求 JSON 解析失败: {error}")),
    };

    let project_root = std::env::current_dir().unwrap_or_else(|_| PathBuf::from("."));
    let mut flags = args[1..].iter();
    while let Some(key) = flags.next() {
        let value = flags
            .next()
            .filter(|v| !v.starts_with("--"))
            .unwrap_or_else(|| fail(&format!("{key} 缺少参数")));
        match key.as_str() {
            "--request" | "--output" => {}
            "--pack-icon" => request.pack_icon = Some(value.clone()),
            "--protect-path" => request.protect_paths.push(value.clone()),
            "--protected-conflict" => {
                request.protected_conflict = Some(match value.as_str() {
                    "warn" => rps_pack::model::ProtectedConflict::Warn,
                    "error" => rps_pack::model::ProtectedConflict::Error,
                    _ => fail("--protected-conflict 必须是 warn 或 error"),
                })
            }
            "--target-format" => {
                request.target_format = Some(
                    value
                        .parse()
                        .unwrap_or_else(|_| fail("--target-format 必须是正整数")),
                )
            }
            _ => fail(&format!("未知参数 {key}")),
        }
    }
    match rps_pack::merge(&request, &project_root, &output) {
        Ok(report) => {
            let line = match serde_json::to_string(&report) {
                Ok(line) => line,
                Err(error) => fail(&format!("报告序列化失败: {error}")),
            };
            emit(&line, true);
            eprintln!(
                "rps-pack: {} 个条目，{} 字节，sha1 {}，用时 {}ms",
                report.entries, report.bytes, report.sha1, report.millis
            );
        }
        Err(error) => {
            eprintln!("rps-pack: {error}");
            let payload = serde_json::json!({ "ok": false, "error": error.to_string() });
            emit(&payload.to_string(), false);
            std::process::exit(2);
        }
    }
}

fn flag(args: &[String], name: &str) -> Option<String> {
    args.iter()
        .position(|arg| arg == name)
        .and_then(|index| args.get(index + 1))
        .cloned()
}

fn fail(message: &str) -> ! {
    eprintln!("rps-pack: {message}");
    let payload = serde_json::json!({ "ok": false, "error": message });
    emit(&payload.to_string(), false);
    std::process::exit(2);
}

/// 把一行 JSON 写到 stdout。读取方提前关闭管道（例如接到 head）不算错误：
/// Rust 默认忽略 SIGPIPE，写失败会返回 EPIPE，直接用 println! 会 panic 并打出噪音。
/// 成功报告退 0、错误报告仍退 2，管道关掉不会把失败伪装成成功。
fn emit(text: &str, success: bool) {
    use std::io::Write;
    let mut stdout = std::io::stdout();
    match writeln!(stdout, "{text}").and_then(|_| stdout.flush()) {
        Ok(()) => {}
        Err(error) if error.kind() == std::io::ErrorKind::BrokenPipe => {
            std::process::exit(if success { 0 } else { 2 })
        }
        Err(error) => {
            eprintln!("rps-pack: 写入报告失败: {error}");
            std::process::exit(2);
        }
    }
}

/// 常驻模式：stdin/stdout 上以 u32 小端长度前缀收发 JSON 帧，空闲超时或 stdin 关闭即退出。
///
/// 请求帧：{"output": "<产物路径>", "request": <merge 的请求对象>}
/// 响应帧：合并报告（ok:true）或 {"ok":false,"error":"..."}；出错不会杀掉进程。
enum ServeInput {
    Frame(Vec<u8>),
    Fatal(String),
}

fn run_serve(args: &[String]) {
    let idle = flag(args, "--idle-seconds")
        .and_then(|value| value.parse::<u64>().ok())
        .unwrap_or(300)
        .max(1);
    // 单帧在途：父进程读到响应后才发下一帧，这里只留一帧的余量。
    let (sender, receiver) = sync_channel::<ServeInput>(1);
    std::thread::Builder::new()
        .name("rps-pack-serve-stdin".to_string())
        .spawn(move || {
            let stdin = std::io::stdin();
            let mut input = stdin.lock();
            loop {
                let mut header = [0u8; 4];
                if input.read_exact(&mut header).is_err() {
                    break;
                }
                let length = u32::from_le_bytes(header) as usize;
                if length == 0 || length > MAX_FRAME_BYTES {
                    let _ = sender.send(ServeInput::Fatal(format!(
                        "帧长度 {length} 不合法：允许 1..{MAX_FRAME_BYTES} 字节"
                    )));
                    break;
                }
                let mut frame = vec![0u8; length];
                if input.read_exact(&mut frame).is_err() {
                    break;
                }
                if sender.send(ServeInput::Frame(frame)).is_err() {
                    break;
                }
            }
        })
        .expect("创建 serve 读线程失败");
    let stdout = std::io::stdout();
    loop {
        match receiver.recv_timeout(Duration::from_secs(idle)) {
            Ok(ServeInput::Frame(frame)) => {
                let payload = serve_frame(&frame);
                let mut output = stdout.lock();
                if write_frame(&mut output, &payload).is_err() {
                    break;
                }
            }
            Ok(ServeInput::Fatal(message)) => {
                let payload = error_json(message);
                let mut output = stdout.lock();
                let _ = write_frame(&mut output, &payload);
                let _ = output.flush();
                std::process::exit(2);
            }
            Err(RecvTimeoutError::Timeout) | Err(RecvTimeoutError::Disconnected) => break,
        }
    }
    std::process::exit(0);
}

const MAX_FRAME_BYTES: usize = 16 * 1024 * 1024;

fn serve_frame(frame: &[u8]) -> Vec<u8> {
    let value: serde_json::Value = match serde_json::from_slice(frame) {
        Ok(value) => value,
        Err(error) => return error_json(format!("请求 JSON 解析失败: {error}")),
    };
    let output = match value.get("output").and_then(serde_json::Value::as_str) {
        Some(text) if !text.trim().is_empty() => Path::new(text).to_path_buf(),
        _ => return error_json("缺少 output".to_string()),
    };
    let request_value = value
        .get("request")
        .cloned()
        .unwrap_or(serde_json::Value::Null);
    let request: Request = match serde_json::from_value(request_value) {
        Ok(request) => request,
        Err(error) => return error_json(format!("请求 JSON 解析失败: {error}")),
    };
    let project_root = std::env::current_dir().unwrap_or_else(|_| PathBuf::from("."));
    match rps_pack::merge(&request, &project_root, &output) {
        Ok(report) => serde_json::to_vec(&report)
            .unwrap_or_else(|error| error_json(format!("报告序列化失败: {error}"))),
        Err(error) => error_json(error.to_string()),
    }
}

fn error_json(message: String) -> Vec<u8> {
    serde_json::to_vec(&serde_json::json!({ "ok": false, "error": message }))
        .unwrap_or_else(|_| b"{\"ok\":false,\"error\":\"serialize failed\"}".to_vec())
}

fn write_frame(output: &mut impl Write, payload: &[u8]) -> std::io::Result<()> {
    output.write_all(&(payload.len() as u32).to_le_bytes())?;
    output.write_all(payload)?;
    output.flush()
}

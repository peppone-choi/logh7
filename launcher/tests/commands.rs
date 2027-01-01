use std::{
    fs,
    io::{Read, Write},
    net::TcpListener,
    path::{Path, PathBuf},
    process::{Command, Output, Stdio},
    thread,
    time::{Duration, Instant},
};

#[test]
fn combined_operations_are_rejected_before_opening_config_or_downloading() {
    let operations: [&[&str]; 6] = [
        &["--setup"],
        &["--check"],
        &["--check-connection"],
        &["--apply-patch", "unused-patch"],
        &["--revert-patch"],
        &["--download-patch", "unused-url", "unused-download"],
    ];

    for first in operations {
        for second in operations {
            let output = Command::new(env!("CARGO_BIN_EXE_logh7-launcher"))
                .args(["--config", "missing-launcher.ini"])
                .args(first)
                .args(second)
                .output()
                .unwrap();
            assert!(!output.status.success(), "{first:?} {second:?}");
            let error = String::from_utf8_lossy(&output.stderr);
            assert!(
                error.contains("명령은 한 번에 하나만 실행하세요"),
                "{first:?} {second:?}: {error}"
            );
        }
    }
}

/// 적용·되돌리기·내려받기가 모두 실패하는 빈 설치 사본.
fn failing_client(name: &str, settings: &str) -> PathBuf {
    let root = std::env::temp_dir().join(format!(
        "logh7-report-sensitive-{name}-{}",
        std::process::id()
    ));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(&root).unwrap();
    fs::write(
        root.join("launcher.ini"),
        format!("client_root=.\nhost=127.0.0.1\nport=47900\naccount=sensitive\n{settings}"),
    )
    .unwrap();
    root
}

fn launcher(root: &Path, args: &[&str]) -> Output {
    Command::new(env!("CARGO_BIN_EXE_logh7-launcher"))
        .current_dir(root)
        .env("NO_PROXY", "127.0.0.1")
        .args(["--config", "launcher.ini"])
        .args(args)
        .output()
        .unwrap()
}

const FAILURES: [(&str, &[&str], &str); 3] = [
    (
        "download",
        &["--download-patch", "unused-url", "out"],
        "패치 내려받기:",
    ),
    ("apply", &["--apply-patch", "missing"], "패치 적용:"),
    ("revert", &["--revert-patch"], "패치 되돌리기:"),
];

#[test]
fn an_enabled_report_sends_only_the_stage_and_version() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let origin = format!("http://{}", listener.local_addr().unwrap());
    let root = failing_client(
        "on",
        &format!("report_failures=true\nreport_url={origin}\n"),
    );
    for (stage, args, reason) in FAILURES {
        let body = format!("stage={stage}&version={}", env!("CARGO_PKG_VERSION"));
        let (request, output) = thread::scope(|scope| {
            let server = scope.spawn(|| {
                let (mut stream, _) = listener.accept().unwrap();
                stream
                    .set_read_timeout(Some(Duration::from_secs(10)))
                    .unwrap();
                let mut request = Vec::new();
                while !request.ends_with(body.as_bytes()) {
                    let mut chunk = [0; 1024];
                    let n = stream.read(&mut chunk).unwrap();
                    assert!(n > 0, "{}", String::from_utf8_lossy(&request));
                    request.extend_from_slice(&chunk[..n]);
                }
                stream
                    .write_all(
                        b"HTTP/1.1 200 OK\r\nContent-Length: 7\r\nConnection: close\r\n\r\ncounted",
                    )
                    .unwrap();
                String::from_utf8(request).unwrap()
            });
            let output = launcher(&root, args);
            (server.join().unwrap(), output)
        });
        let error = String::from_utf8_lossy(&output.stderr);
        assert_eq!(output.status.code(), Some(1), "{error}");
        assert!(
            error.contains(reason) && error.contains("알렸습니다"),
            "{error}"
        );
        let (head, sent) = request.split_once("\r\n\r\n").unwrap();
        assert_eq!(sent, body);
        assert!(
            head.starts_with("POST /api/launcher-failure HTTP/1.1\r\n"),
            "{head}"
        );
        let head = head.to_ascii_lowercase();
        assert!(head.contains(&format!("\r\norigin: {origin}")), "{head}");
        assert!(
            head.contains("\r\ncontent-type: application/x-www-form-urlencoded"),
            "{head}"
        );
        assert!(!head.contains("sensitive"), "{head}");
    }
    fs::remove_dir_all(&root).unwrap();
}

#[test]
fn nothing_is_sent_unless_the_player_turned_reporting_on() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    listener.set_nonblocking(true).unwrap();
    let url = format!("report_url=http://{}\n", listener.local_addr().unwrap());
    for settings in [url.clone(), format!("report_failures=false\n{url}")] {
        let root = failing_client("off", &settings);
        for (_, args, reason) in FAILURES {
            let output = launcher(&root, args);
            let error = String::from_utf8_lossy(&output.stderr);
            assert_eq!(output.status.code(), Some(1), "{error}");
            assert!(
                error.contains(reason) && !error.contains("운영자"),
                "{error}"
            );
        }
        fs::remove_dir_all(&root).unwrap();
    }
    assert_eq!(
        listener.accept().unwrap_err().kind(),
        std::io::ErrorKind::WouldBlock
    );
}

#[test]
fn an_unanswered_report_keeps_the_result_and_ends_soon() {
    // 연결은 받지만 답하지 않는 서버.
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let root = failing_client(
        "slow",
        &format!(
            "report_failures=true\nreport_url=http://{}\n",
            listener.local_addr().unwrap()
        ),
    );
    let started = Instant::now();
    let output = launcher(&root, &["--revert-patch"]);
    let error = String::from_utf8_lossy(&output.stderr);
    assert_eq!(output.status.code(), Some(1), "{error}");
    assert!(
        error.contains("패치 되돌리기: 적용된 패치가 없습니다")
            && error.contains("알리지 못했습니다"),
        "{error}"
    );
    assert!(
        started.elapsed() < Duration::from_secs(10),
        "{:?}",
        started.elapsed()
    );
    fs::remove_dir_all(&root).unwrap();
}

/// 새 Windows에 없는 DLL이 필요하면 플레이어의 PC에서 런처가 열리지 않는다.
#[cfg(all(windows, target_env = "msvc"))]
#[test]
fn the_launcher_needs_no_visual_cpp_runtime() {
    let image = fs::read(env!("CARGO_BIN_EXE_logh7-launcher"))
        .unwrap()
        .to_ascii_lowercase();
    for name in [&b"vcruntime140"[..], b"api-ms-win-crt-"] {
        assert!(
            !image.windows(name.len()).any(|part| part == name),
            "{}",
            String::from_utf8_lossy(name)
        );
    }
}

/// 개발용 환경 변수를 지우고, 한글과 공백이 있는 빈 폴더에서 설정부터 되돌리기까지 실행한다.
#[cfg(windows)]
#[test]
fn a_new_player_goes_from_setup_to_recovery_in_an_empty_folder() {
    let root = std::env::temp_dir().join(format!("은하 영웅 전설 새 설치-{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    let game = root.join("게임 폴더");
    fs::create_dir_all(game.join("exe")).unwrap();
    fs::create_dir_all(game.join("data")).unwrap();
    fs::write(game.join("exe/G7MTClient.exe"), b"client").unwrap();
    fs::write(game.join("data/menu.dat"), b"original").unwrap();
    let launcher = root.join("logh7-launcher.exe");
    fs::copy(env!("CARGO_BIN_EXE_logh7-launcher"), &launcher).unwrap();

    let run = |args: &[&str], input: &str| {
        let mut child = Command::new(&launcher)
            .current_dir(&root)
            .env_clear()
            .env("SystemRoot", std::env::var_os("SystemRoot").unwrap())
            .args(args)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .unwrap();
        // 입력을 읽지 않는 명령은 먼저 끝날 수 있다.
        let _ = child.stdin.take().unwrap().write_all(input.as_bytes());
        let output = child.wait_with_output().unwrap();
        (
            output.status.success(),
            String::from_utf8_lossy(&output.stdout).into_owned()
                + &String::from_utf8_lossy(&output.stderr),
        )
    };

    let (ok, text) = run(&["--check"], "");
    assert!(!ok && text.contains("--setup"), "{text}");

    let login = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = login.local_addr().unwrap().port();
    let wrong = format!("127.0.0.1\n{port}\n없는 폴더\nnewpilot\n");
    let (ok, text) = run(&["--setup"], &wrong);
    assert!(!ok && text.contains("게임 설치 폴더"), "{text}");
    assert!(!root.join("launcher.ini").exists());
    // 탐색기의 「경로로 복사」가 붙이는 따옴표까지 그대로 붙여 넣는다.
    let answers = format!("127.0.0.1\n{port}\n\"{}\"\nnewpilot\n", game.display());
    let (ok, text) = run(&["--setup"], &answers);
    assert!(ok, "{text}");

    thread::scope(|scope| {
        scope.spawn(|| {
            let (mut stream, _) = login.accept().unwrap();
            let mut request = [0; 10];
            stream.read_exact(&mut request).unwrap();
            stream.write_all(b"\0\x08\0\x38LOGH7!").unwrap();
        });
        let (ok, text) = run(&["--check-connection"], "");
        assert!(ok && text.contains("응답합니다"), "{text}");
    });
    drop(login);
    let (ok, text) = run(&["--check-connection"], "");
    assert!(!ok && text.contains("주소와 포트를 확인"), "{text}");

    // sha256("client"), sha256("korean"), sha256("dll")
    let list = "LOGH7-PATCH-1\n\
        client\t948fe603f61dc036b5c596dc09fe3ce3f3d30dc90f024c85f3c82db2ccab679d\n\
        file\tdata/menu.dat\te35fbb1a86bcd6f6736a4e44e9ebe408465f0d28fba23421191a9ea64168fac5\n\
        file\texe/dinput8.dll\t0343b13708cd52d33ecbb1043b5ae145e73a532bdccf7de6925db5cce6054fd3\n";
    let server = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("http://{}/patch", server.local_addr().unwrap());
    let serve = |requests: usize, cut: &str| {
        for _ in 0..requests {
            let (mut stream, _) = server.accept().unwrap();
            let mut request = Vec::new();
            while !request.ends_with(b"\r\n\r\n") {
                let mut byte = [0];
                stream.read_exact(&mut byte).unwrap();
                request.push(byte[0]);
            }
            let request = String::from_utf8(request).unwrap();
            let path = request.split(' ').nth(1).unwrap();
            let body: &[u8] = match path {
                "/patch/patch.manifest" => list.as_bytes(),
                "/patch/data/menu.dat" => b"korean",
                "/patch/exe/dinput8.dll" => b"dll",
                _ => panic!("{path}"),
            };
            write!(
                stream,
                "HTTP/1.0 200 OK\r\nContent-Length: {}\r\n\r\n",
                body.len()
            )
            .unwrap();
            let sent = if path == cut { 1 } else { body.len() };
            stream.write_all(&body[..sent]).unwrap();
        }
    };
    let download = ["--download-patch", url.as_str(), "한국어 패치"];
    thread::scope(|scope| {
        scope.spawn(|| serve(3, "/patch/exe/dinput8.dll"));
        let (ok, text) = run(&download, "");
        assert!(!ok && text.contains("본문을 읽지 못했습니다"), "{text}");
    });
    assert!(!root.join("한국어 패치").exists());
    thread::scope(|scope| {
        scope.spawn(|| serve(2, ""));
        let (ok, text) = run(&download, "");
        assert!(ok && text.contains("이어받기"), "{text}");
    });

    let (ok, text) = run(&["--apply-patch", "한국어 패치"], "");
    assert!(ok, "{text}");
    assert_eq!(fs::read(game.join("data/menu.dat")).unwrap(), b"korean");
    let (ok, text) = run(&["--apply-patch", "한국어 패치"], "");
    assert!(!ok && text.contains("--revert-patch"), "{text}");
    // 적용 중 전원이 꺼진 상태: 마지막 파일이 덜 쓰였다.
    let state = game.join("logh7-patch.state");
    let record = fs::read_to_string(&state).unwrap();
    fs::write(&state, record + "pending\n").unwrap();
    fs::write(game.join("exe/dinput8.dll"), b"d").unwrap();
    let (ok, text) = run(&["--revert-patch"], "");
    assert!(ok, "{text}");
    assert_eq!(fs::read(game.join("data/menu.dat")).unwrap(), b"original");
    assert!(!game.join("exe/dinput8.dll").exists() && !state.exists());
    let (ok, text) = run(&["--apply-patch", "한국어 패치"], "");
    assert!(ok, "{text}");
    fs::remove_dir_all(&root).unwrap();
}

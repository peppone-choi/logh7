use std::{
    fs,
    io::{Read, Write},
    net::TcpListener,
    path::{Path, PathBuf},
    process::{Command, Output},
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

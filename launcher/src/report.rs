//! 패치 실패 보고. 작성: Peppone Choi.
//!
//! 플레이어가 `launcher.ini`에서 켰을 때만 포털에 실패 단계와 런처 버전을 한 번 보낸다.
//! 계정·경로·주소·오류 문장은 보내지 않고, 보내지 못해도 런처의 결과는 바뀌지 않는다.
use std::time::Duration;

const PATH: &str = "/api/launcher-failure";
/// 이름 찾기부터 응답까지 전체 제한 시간. 다시 시도하지 않는다.
const TIMEOUT: Duration = Duration::from_secs(3);

/// 서버(`LauncherFailures.kt`)가 받는 코드와 같아야 한다.
#[derive(Clone, Copy)]
pub enum Stage {
    Download,
    Apply,
    Revert,
}

impl Stage {
    fn code(self) -> &'static str {
        match self {
            Self::Download => "download",
            Self::Apply => "apply",
            Self::Revert => "revert",
        }
    }
}

/// 경로 없는 `https://이름[:포트]`. 로컬 시험에서는 루프백의 `http://`도 받는다.
pub fn parse_origin(text: &str) -> Result<String, String> {
    let origin = text.strip_suffix('/').unwrap_or(text).to_ascii_lowercase();
    let valid = origin.split_once("://").is_some_and(|(scheme, authority)| {
        let (host, port) = match authority.split_once(':') {
            Some((host, port)) => (host, Some(port)),
            None => (authority, None),
        };
        !host.is_empty()
            && host
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"-.".contains(&b))
            && port.is_none_or(|port| crate::config::parse_port(port).is_ok())
            && (scheme == "https"
                || (scheme == "http" && matches!(host, "127.0.0.1" | "localhost")))
    });
    if valid {
        Ok(origin)
    } else {
        Err("report_url에는 경로 없는 https:// 포털 주소를 지정하세요".into())
    }
}

/// 서버가 받아들였으면 true.
pub fn send(origin: &str, stage: Stage) -> bool {
    let secure = origin.starts_with("https://");
    let mut config = ureq::Agent::config_builder()
        .https_only(secure)
        .max_redirects(0)
        .timeout_global(Some(TIMEOUT));
    if secure {
        let Ok(tls) = crate::download::system_tls() else {
            return false;
        };
        config = config.tls_config(tls);
    }
    config
        .build()
        .new_agent()
        .post(format!("{origin}{PATH}"))
        // 포털은 자기 주소와 같은 Origin의 요청만 받는다.
        .header("Origin", origin)
        .header("Content-Type", "application/x-www-form-urlencoded")
        .send(format!(
            "stage={}&version={}",
            stage.code(),
            env!("CARGO_PKG_VERSION")
        ))
        // 따라가지 않은 리다이렉트는 오류가 아닌 3xx로 돌아온다.
        .is_ok_and(|response| response.status().as_u16() == 200)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};

    #[test]
    fn only_a_200_answer_counts_as_reported() {
        for (status, expected) in [
            ("200 OK", true),
            ("302 Found\r\nLocation: /moved", false),
            ("429 Too Many Requests", false),
        ] {
            let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
            let origin = format!("http://{}", listener.local_addr().unwrap());
            let server = std::thread::spawn(move || {
                let (mut stream, _) = listener.accept().unwrap();
                let mut request = Vec::new();
                let mut buffer = [0; 1024];
                while !String::from_utf8_lossy(&request).contains("&version=") {
                    let read = stream.read(&mut buffer).unwrap();
                    assert!(read > 0);
                    request.extend_from_slice(&buffer[..read]);
                }
                write!(
                    stream,
                    "HTTP/1.1 {status}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                )
                .unwrap();
            });
            assert_eq!(send(&origin, Stage::Download), expected, "{status}");
            server.join().unwrap();
        }
    }

    #[test]
    fn only_a_bare_https_or_loopback_origin_is_accepted() {
        for (text, expected) in [
            ("https://Portal.example/", "https://portal.example"),
            ("https://portal.example:8443", "https://portal.example:8443"),
            ("http://127.0.0.1:48174", "http://127.0.0.1:48174"),
        ] {
            assert_eq!(parse_origin(text).unwrap(), expected);
        }
        for text in [
            "portal.example",
            "http://portal.example",
            "http://127.0.0.1.example",
            "https://",
            "https://user@portal.example",
            "https://portal.example/path",
            "https://portal.example?x",
            "https://portal.example:0",
        ] {
            assert!(parse_origin(text).is_err(), "{text}");
        }
    }
}

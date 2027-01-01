use std::{
    collections::BTreeMap,
    net::Ipv4Addr,
    path::{Path, PathBuf},
};

#[derive(Debug)]
pub struct Config {
    pub client_root: PathBuf,
    pub host: Ipv4Addr,
    pub port: u16,
    pub account: String,
    pub session: u16,
    pub credential: String,
    pub login_ui: bool,
    /// 화면 크기(GraphicConfig.txt). 없으면 클라이언트 설정을 그대로 둔다.
    pub resolution: Option<(u32, u32)>,
    /// 게임 화면 전체 배율. auto(기본)는 보기 창이 1080보다 높으면 높이÷1080, 1은 끄기.
    pub ui_scale: String,
    /// 패치 실패를 알릴 포털 주소. `report_failures=true`일 때만 있고, 없으면 아무것도 보내지 않는다.
    pub report_origin: Option<String>,
}

/// `auto` 또는 1~4 사이 수. DLL이 LOGH7_UI_SCALE로 받는다.
pub fn parse_ui_scale(text: &str) -> Result<String, String> {
    let text = text.trim();
    if text.is_empty() || text.eq_ignore_ascii_case("auto") {
        return Ok("auto".into());
    }
    match text.parse::<f32>() {
        Ok(value) if (1.0..=4.0).contains(&value) => Ok(text.to_owned()),
        _ => Err("ui_scale은 auto 또는 1~4 사이 수입니다".into()),
    }
}

pub(crate) fn parse_host(text: &str) -> Result<Ipv4Addr, &'static str> {
    let host: Ipv4Addr = text
        .parse()
        .map_err(|_| "host에는 IPv4 주소가 필요합니다")?;
    if host.is_unspecified() || host.is_multicast() || host.is_broadcast() {
        return Err("접속 가능한 IPv4 주소를 지정하세요");
    }
    Ok(host)
}

pub(crate) fn parse_port(text: &str) -> Result<u16, &'static str> {
    text.parse::<u16>()
        .ok()
        .filter(|port| *port > 0)
        .ok_or("port 범위는 1~65535입니다")
}

impl Config {
    pub fn parse(text: &str, directory: &Path) -> Result<Self, String> {
        let mut values = BTreeMap::new();
        for (index, line) in text.trim_start_matches('\u{feff}').lines().enumerate() {
            let line = line.trim();
            if line.is_empty() || line.starts_with('#') {
                continue;
            }
            let (key, value) = line
                .split_once('=')
                .ok_or_else(|| format!("설정 {}행에 =가 없습니다", index + 1))?;
            let key = key.trim();
            if ![
                "client_root",
                "host",
                "port",
                "account",
                "session",
                "credential",
                "login_ui",
                "resolution",
                "ui_scale",
                "report_failures",
                "report_url",
            ]
            .contains(&key)
            {
                return Err(format!("알 수 없는 설정 키: {key}"));
            }
            if values.insert(key, value.trim()).is_some() {
                return Err(format!("중복 설정 키: {key}"));
            }
        }
        let required = |key| {
            values
                .get(key)
                .copied()
                .filter(|v| !v.is_empty())
                .ok_or_else(|| format!("필수 설정 누락: {key}"))
        };
        let host = parse_host(required("host")?)?;
        let port = parse_port(required("port")?)?;
        let session = values
            .get("session")
            .unwrap_or(&"1")
            .parse::<u16>()
            .ok()
            .filter(|p| *p > 0)
            .ok_or("session 범위는 1~65535입니다")?;
        let account = required("account")?.to_owned();
        let credential = values.get("credential").unwrap_or(&"dummy").to_string();
        for (key, value, limit) in [("account", &account, 30), ("credential", &credential, 10)] {
            if value.is_empty()
                || value.len() > limit
                || !value
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"_-.@".contains(&b))
            {
                return Err(format!(
                    "{key}: 영문·숫자·_-.@ 문자 1~{limit}자를 사용하세요"
                ));
            }
        }
        let login_ui = match values.get("login_ui").copied().unwrap_or("false") {
            "true" => true,
            "false" => false,
            _ => return Err("login_ui는 true 또는 false입니다".into()),
        };
        let report_url = values
            .get("report_url")
            .filter(|v| !v.is_empty())
            .map(|v| crate::report::parse_origin(v))
            .transpose()?;
        let report_origin = match values.get("report_failures").copied().unwrap_or("false") {
            "true" => Some(report_url.ok_or("report_failures=true이면 report_url이 필요합니다")?),
            "false" => None,
            _ => return Err("report_failures는 true 또는 false입니다".into()),
        };
        let resolution = values
            .get("resolution")
            .filter(|v| !v.is_empty())
            .map(|v| crate::graphic_config::parse_resolution(v))
            .transpose()?;
        let ui_scale = parse_ui_scale(values.get("ui_scale").copied().unwrap_or("auto"))?;
        Ok(Self {
            resolution,
            ui_scale,
            client_root: directory.join(required("client_root")?),
            host,
            port,
            account,
            session,
            credential,
            login_ui,
            report_origin,
        })
    }

    pub fn arguments(&self) -> Vec<String> {
        let mut args = vec![
            self.host.to_string(),
            self.port.to_string(),
            self.account.clone(),
        ];
        if !self.login_ui {
            args.extend([self.session.to_string(), self.credential.clone()]);
        }
        args
    }

    pub fn executable(&self) -> Result<PathBuf, String> {
        let root = self
            .client_root
            .canonicalize()
            .map_err(|_| "게임 설치 폴더(client_root)를 찾지 못했습니다. 경로를 확인하세요")?;
        if !root.join("data").is_dir() {
            return Err("게임 설치 폴더(client_root)에 data 폴더가 없습니다. exe와 data가 함께 있는 폴더를 지정하세요".into());
        }
        let exe = root.join("exe/G7MTClient.exe");
        if !exe.is_file() {
            return Err("게임 설치 폴더(client_root)에 exe/G7MTClient.exe가 없습니다. exe와 data가 함께 있는 폴더를 지정하세요".into());
        }
        Ok(exe)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    const BASE: &str = "client_root=client copy\nhost=127.0.0.1\nport=47900\naccount=ginei00";
    #[test]
    fn config_uses_config_directory_and_exact_client_arguments() {
        let config = Config::parse(BASE, Path::new("config")).unwrap();
        assert_eq!(config.client_root, Path::new("config").join("client copy"));
        assert_eq!(
            config.arguments(),
            ["127.0.0.1", "47900", "ginei00", "1", "dummy"]
        );
        let config =
            Config::parse(&format!("\u{feff}{BASE}\nlogin_ui=true\n"), Path::new(".")).unwrap();
        assert_eq!(config.arguments(), ["127.0.0.1", "47900", "ginei00"]);
    }
    #[test]
    fn ui_scale_defaults_to_auto_and_accepts_one_to_four() {
        assert_eq!(
            Config::parse(BASE, Path::new(".")).unwrap().ui_scale,
            "auto"
        );
        for (value, expected) in [("AUTO", "auto"), ("1", "1"), ("1.5", "1.5"), ("4", "4")] {
            let config =
                Config::parse(&format!("{BASE}\nui_scale={value}"), Path::new(".")).unwrap();
            assert_eq!(config.ui_scale, expected);
        }
        for value in ["0.5", "5", "big"] {
            assert!(Config::parse(&format!("{BASE}\nui_scale={value}"), Path::new(".")).is_err());
        }
    }
    #[test]
    fn failure_reports_need_both_the_switch_and_an_address() {
        let origin = |suffix: &str| {
            Config::parse(&format!("{BASE}{suffix}"), Path::new(".")).map(|c| c.report_origin)
        };
        let url = "\nreport_url=https://portal.example/";
        assert_eq!(origin(""), Ok(None));
        assert_eq!(origin(url), Ok(None));
        assert_eq!(origin(&format!("{url}\nreport_failures=false")), Ok(None));
        assert_eq!(
            origin(&format!("{url}\nreport_failures=true")),
            Ok(Some("https://portal.example".into()))
        );
        assert!(origin("\nreport_failures=true").is_err());
        assert!(origin(&format!("{url}\nreport_failures=yes")).is_err());
        assert!(origin("\nreport_url=http://portal.example").is_err());
    }
    #[test]
    fn rejects_ambiguous_or_unrepresentable_configuration_without_echoing_secrets() {
        for suffix in [
            "\nport=12",
            "\nunknown=value",
            "\ncredential=bad password",
            "\ncredential=verylongpassword",
            "\nlogin_ui=yes",
        ] {
            assert!(Config::parse(&format!("{BASE}{suffix}"), Path::new(".")).is_err());
        }
        for port in ["0", "65536", "-1", "abc"] {
            assert!(Config::parse(&BASE.replace("47900", port), Path::new(".")).is_err());
        }
        assert!(Config::parse(&BASE.replace("127.0.0.1", "::1"), Path::new(".")).is_err());
        let error = Config::parse(
            &format!("{BASE}\ncredential=secret with spaces"),
            Path::new("."),
        )
        .unwrap_err();
        assert!(!error.contains("secret"));
    }
}

//! 새 PC에서 달라지는 Windows 환경 확인. 작성: Peppone Choi.
//!
//! 원본은 유니코드가 아닌 프로그램이라 한글 입력과 파일 경로가 시스템 로캘의 코드 페이지를 거친다.
//! 시스템 설정은 바꾸지 않고 안내만 한다.
use std::path::Path;

const KOREAN: u32 = 949;

fn notices(code_page: u32, path_fits: bool) -> Vec<String> {
    let mut lines = Vec::new();
    if code_page != KOREAN {
        lines.push(format!(
            "Windows 시스템 로캘이 한국어가 아닙니다(코드 페이지 {code_page}). 게임에서 한글이 깨지거나 입력되지 않을 수 있습니다. 제어판의 국가 또는 지역 > 관리자 옵션 > 시스템 로캘 변경에서 한국어를 고르고 UTF-8 베타 항목을 끈 뒤 다시 시작하세요"
        ));
    }
    if !path_fits {
        lines.push("게임 폴더 경로에 시스템 로캘로 표현할 수 없는 글자가 있습니다. C:\\Games\\LOGH7처럼 영문 경로로 옮기세요".into());
    }
    lines
}

#[cfg(windows)]
mod windows {
    use std::{ffi::c_void, os::windows::ffi::OsStrExt, path::Path, ptr};
    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn GetACP() -> u32;
        fn GetConsoleProcessList(list: *mut u32, count: u32) -> u32;
        fn WideCharToMultiByte(
            code_page: u32,
            flags: u32,
            text: *const u16,
            length: i32,
            output: *mut c_void,
            capacity: i32,
            default: *const c_void,
            used_default: *mut i32,
        ) -> i32;
    }
    pub fn code_page() -> u32 {
        unsafe { GetACP() }
    }
    pub fn fits(path: &Path, code_page: u32) -> bool {
        const UTF8: u32 = 65001;
        const NO_BEST_FIT: u32 = 0x400;
        if code_page == UTF8 {
            return true;
        }
        let text: Vec<u16> = path.as_os_str().encode_wide().collect();
        let Ok(length) = i32::try_from(text.len()) else {
            return false;
        };
        let mut replaced = 0;
        let bytes = unsafe {
            WideCharToMultiByte(
                code_page,
                NO_BEST_FIT,
                text.as_ptr(),
                length,
                ptr::null_mut(),
                0,
                ptr::null(),
                &mut replaced,
            )
        };
        bytes > 0 && replaced == 0
    }
    /// 탐색기에서 두 번 눌러 열린 창은 런처 혼자 쓰므로 끝나는 즉시 닫힌다.
    pub fn closes_with_us() -> bool {
        let mut list = [0; 2];
        unsafe { GetConsoleProcessList(list.as_mut_ptr(), 2) == 1 }
    }
}

#[cfg(windows)]
pub fn check(root: &Path) -> Vec<String> {
    let code_page = windows::code_page();
    notices(code_page, windows::fits(root, code_page))
}
#[cfg(not(windows))]
pub fn check(_: &Path) -> Vec<String> {
    notices(KOREAN, true)
}

/// 오류를 읽기 전에 창이 닫히지 않게 한다.
pub fn wait_before_closing() {
    #[cfg(windows)]
    if windows::closes_with_us() && std::io::IsTerminal::is_terminal(&std::io::stdin()) {
        eprintln!("Enter 키를 누르면 창을 닫습니다");
        let _ = std::io::stdin().read_line(&mut String::new());
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a_different_locale_or_an_unrepresentable_path_is_mentioned() {
        assert!(notices(KOREAN, true).is_empty());
        let other = notices(65001, true);
        assert!(other.len() == 1 && other[0].contains("65001"), "{other:?}");
        assert!(notices(KOREAN, false)[0].contains("영문 경로"));
    }

    #[cfg(windows)]
    #[test]
    fn korean_and_spaced_paths_fit_the_korean_code_page() {
        let korean = Path::new("C:\\게임 폴더\\은하영웅전설 7");
        assert!(windows::fits(korean, KOREAN));
        assert!(!windows::fits(korean, 1252));
        assert!(!windows::fits(Path::new("C:\\Jeux é"), KOREAN));
        assert!(windows::fits(korean, 65001));
    }
}

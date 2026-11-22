//! Abre um comando num terminal visível (logins oficiais: `codex login`, `claude auth login`, `tailscale up`).

use std::path::Path;
use std::process::Command;

/// Aspas para sh.
pub fn sh_quote(s: &str) -> String {
    if !s.is_empty() && s.chars().all(|c| c.is_ascii_alphanumeric() || "-_./:=@".contains(c)) {
        s.to_string()
    } else {
        format!("'{}'", s.replace('\'', "'\\''"))
    }
}

/// Monta o script .command (macOS) / sh (Linux) que roda o comando e mantém a janela aberta.
pub fn unix_script(argv: &[String], path_env: &str) -> String {
    let cmd: Vec<String> = argv.iter().map(|a| sh_quote(a)).collect();
    format!(
        "#!/bin/sh\nexport PATH={}\nclear\necho '$ {}'\n{}\necho\necho 'Pronto. Pode fechar esta janela e voltar ao Dita Desktop.'\nexec \"${{SHELL:-/bin/sh}}\" -l\n",
        sh_quote(path_env),
        cmd.join(" ").replace('\'', ""),
        cmd.join(" ")
    )
}

pub fn open_in_terminal(argv: &[String], path_env: &str, scratch: &Path) -> Result<(), String> {
    if argv.is_empty() {
        return Err("comando vazio".into());
    }
    #[cfg(target_os = "macos")]
    {
        let script = scratch.join(format!("dita-{}.command", std::process::id()));
        crate::config::write_private(&script, unix_script(argv, path_env).as_bytes()).map_err(|e| e.to_string())?;
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&script, std::fs::Permissions::from_mode(0o700)).map_err(|e| e.to_string())?;
        Command::new("/usr/bin/open").args(["-a", "Terminal"]).arg(&script).spawn().map_err(|e| e.to_string())?;
        Ok(())
    }
    #[cfg(target_os = "windows")]
    {
        let _ = scratch;
        use std::os::windows::process::CommandExt;
        let line: Vec<String> = argv.iter().map(|a| if a.contains(' ') { format!("\"{a}\"") } else { a.clone() }).collect();
        Command::new("cmd")
            .raw_arg(format!("/C start \"Dita\" cmd /K {}", line.join(" ")))
            .env("PATH", path_env)
            .spawn()
            .map_err(|e| e.to_string())?;
        Ok(())
    }
    #[cfg(all(unix, not(target_os = "macos")))]
    {
        let script = scratch.join(format!("dita-{}.sh", std::process::id()));
        crate::config::write_private(&script, unix_script(argv, path_env).as_bytes()).map_err(|e| e.to_string())?;
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&script, std::fs::Permissions::from_mode(0o700)).map_err(|e| e.to_string())?;
        let s = script.display().to_string();
        let tries: [(&str, Vec<&str>); 6] = [
            ("x-terminal-emulator", vec!["-e", &s]),
            ("gnome-terminal", vec!["--", &s]),
            ("konsole", vec!["-e", &s]),
            ("xfce4-terminal", vec!["-x", &s]),
            ("kitty", vec![&s]),
            ("xterm", vec!["-e", &s]),
        ];
        for (term, args) in tries {
            if crate::detect::which(term, path_env).is_some() && Command::new(term).args(&args).env("PATH", path_env).spawn().is_ok() {
                return Ok(());
            }
        }
        Err(format!("Não achei um terminal. Rode você mesmo: {}", argv.join(" ")))
    }
}

/// Abre uma URL https no navegador padrão.
pub fn open_url(url: &str) -> Result<(), String> {
    if !url.starts_with("https://") || url.chars().any(|c| c.is_whitespace() || c == '"') {
        return Err("só abro links https".into());
    }
    #[cfg(target_os = "macos")]
    let r = Command::new("/usr/bin/open").arg(url).spawn();
    #[cfg(target_os = "windows")]
    let r = Command::new("rundll32").args(["url.dll,FileProtocolHandler", url]).spawn();
    #[cfg(all(unix, not(target_os = "macos")))]
    let r = Command::new("xdg-open").arg(url).spawn();
    r.map(|_| ()).map_err(|e| e.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn aspas() {
        assert_eq!(sh_quote("codex"), "codex");
        assert_eq!(sh_quote("/Applications/Tailscale.app/Contents/MacOS/Tailscale"), "/Applications/Tailscale.app/Contents/MacOS/Tailscale");
        assert_eq!(sh_quote("a b"), "'a b'");
        assert_eq!(sh_quote("it's"), "'it'\\''s'");
        let s = unix_script(&["/x y/codex".into(), "login".into()], "/usr/bin:/bin");
        assert!(s.contains("'/x y/codex' login\n"));
        assert!(s.contains("export PATH=/usr/bin:/bin"));
    }

    #[test]
    fn so_https() {
        assert!(open_url("http://x").is_err());
        assert!(open_url("file:///etc/passwd").is_err());
        assert!(open_url("https://a b").is_err());
    }
}

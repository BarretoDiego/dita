// Sem console extra no Windows em release.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

fn main() {
    #[cfg(target_os = "linux")]
    if std::env::args().nth(1).as_deref() == Some("--relay-service") {
        let dir = std::env::args_os().nth(2).expect("informe o diretório de configuração");
        if let Err(e) = dita_desktop_lib::serve_linux(std::path::Path::new(&dir)) {
            eprintln!("Dita: {e}");
            std::process::exit(1);
        }
        return;
    }
    dita_desktop_lib::run();
}

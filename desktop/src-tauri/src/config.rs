//! Configuração do app (token, portas, modos de conexão), salva em JSON com permissão 0600.

use crate::secrets;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};

pub const CONFIG_FILE: &str = "config.json";

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
#[serde(rename_all = "camelCase", default)]
pub struct Config {
    /// Token do relay (Bearer). Segredo: nunca vai para log.
    pub token: String,
    /// Nome mostrado no celular ao parear.
    pub device_name: String,
    /// Porta HTTP local (127.0.0.1) do relay.
    pub relay_port: u16,
    pub tailscale_enabled: bool,
    /// Porta HTTPS do `tailscale serve`.
    pub tailscale_https_port: u16,
    pub lan_enabled: bool,
    /// Porta HTTPS na rede local (certificado próprio).
    pub lan_port: u16,
    /// URLs HTTPS próprias (proxy reverso etc.).
    pub custom_urls: Vec<String>,
    /// Chave gratuita do Google AI Studio (opcional). Segredo.
    pub gemini_api_key: String,
    #[serde(skip_serializing)] // Migrado de config.json para o arquivo portátil.
    pub writing: WritingServer,
    pub writing_keys: BTreeMap<String, String>,
    pub writing_api_key_base: String,
    pub writing_api_key: String,
    /// Modelo local (Qwen3-ASR .gguf), opcional.
    pub local_model_path: String,
    /// Caminho do node, se quiser fixar um (vazio = detectar).
    pub node_path: String,
    /// Pasta do relay, se quiser usar outra (vazio = a que vem com o app).
    pub relay_dir: String,
    /// Sobe o relay quando o app abre.
    pub auto_start_relay: bool,
    /// No macOS, fica só na barra de menu (sem ícone no Dock). Nos outros sistemas não muda nada.
    pub menu_bar_only: bool,
    /// Serviço de usuário voice-relay.service provisionado no Linux.
    pub linux_user_service: bool,
    /// Aparelhos da tailnet (tela Aparelhos).
    pub fleet: FleetConfig,
    /// Área de transferência compartilhada com o celular: o que você copia aqui vai para o celular.
    /// Ligada por padrão (o celular só manda quando a pessoa toca em "Enviar ao computador").
    pub clip_sync: bool,
    /// Token deste computador no Dita de outro nó (para a área de transferência), pelo nome DNS do nó.
    /// Segredo: nunca vai para log nem para a tela. Só vale para aquele nó.
    pub clip_tokens: BTreeMap<String, String>,
    pub clip_origin: String,
    pub clip_hub: String,
    pub clip_peer: String,
    pub clip_hubs: BTreeMap<String, String>,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
#[serde(rename_all = "camelCase", default)]
pub struct WritingServer {
    pub enabled: bool,
    pub default_agent: String,
    pub models: BTreeMap<String, String>,
    pub ollama_url: String,
    pub ollama_model: String,
    pub api_base: String,
    pub api_model: String,
}

impl Default for WritingServer {
    fn default() -> Self {
        Self { enabled: true, default_agent: "ollama".into(), models: BTreeMap::new(), ollama_url: "http://127.0.0.1:11434".into(), ollama_model: "gemma3:4b".into(),
            api_base: String::new(), api_model: String::new() }
    }
}

impl WritingServer {
    pub fn read(dir: &Path) -> std::io::Result<Self> {
        serde_json::from_slice(&fs::read(dir.join("writing.json"))?).map_err(std::io::Error::other)
    }
    pub fn save(&self, dir: &Path) -> std::io::Result<()> {
        write_private(&dir.join("writing.json"), &serde_json::to_vec_pretty(self)?)
    }
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct FleetConfig {
    /// Nome DNS do nó que serve o celular (o QR de pareamento sai dele). Vazio = este computador.
    pub server_node: String,
    /// Página de download do app Android, mostrada em QR para celulares da tailnet.
    pub android_url: String,
    /// Preferências e última verificação de cada nó, pelo nome DNS.
    pub nodes: BTreeMap<String, NodePrefs>,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct NodePrefs {
    /// Usuário remoto (vazio = o usuário deste computador).
    pub user: String,
    /// "auto" (Tailscale SSH quando o nó tem), "tailscale" ou "ssh".
    pub transport: String,
    /// Porta HTTPS do `tailscale serve` lá (0 = 8460).
    pub https_port: u16,
    /// Porta local do relay lá (0 = 3140).
    pub relay_port: u16,
    pub inspect: Option<crate::remote::Inspect>,
}

impl Default for Config {
    fn default() -> Self {
        Config {
            token: String::new(),
            device_name: String::new(),
            relay_port: 3140,
            tailscale_enabled: false,
            tailscale_https_port: 8460,
            lan_enabled: false,
            lan_port: 3141,
            custom_urls: Vec::new(),
            gemini_api_key: String::new(),
            writing: WritingServer::default(),
            writing_keys: BTreeMap::new(),
            writing_api_key_base: String::new(),
            writing_api_key: String::new(),
            local_model_path: String::new(),
            node_path: String::new(),
            relay_dir: String::new(),
            auto_start_relay: true,
            menu_bar_only: false,
            linux_user_service: false,
            fleet: FleetConfig::default(),
            clip_sync: true,
            clip_tokens: BTreeMap::new(),
            clip_origin: String::new(),
            clip_hub: String::new(),
            clip_peer: String::new(),
            clip_hubs: BTreeMap::new(),
        }
    }
}

impl Config {
    /// Corrige valores inválidos e preenche o que falta (token novo, nome do computador).
    pub fn normalize(&mut self, default_name: &str) -> bool {
        let mut changed = false;
        if self.clip_origin.len() != 32 || !self.clip_origin.bytes().all(|b| b.is_ascii_hexdigit()) {
            self.clip_origin = secrets::generate_token()[..32].to_string();
            changed = true;
        }
        if !secrets::is_valid_token(&self.token) {
            self.token = secrets::generate_token();
            changed = true;
        }
        if self.device_name.trim().is_empty() {
            self.device_name = if default_name.trim().is_empty() { "Meu computador".into() } else { default_name.trim().into() };
            changed = true;
        }
        // token de área de transferência inválido some (o próximo pareamento traz outro)
        let before = self.clip_tokens.len();
        self.clip_tokens.retain(|_, t| secrets::is_valid_token(t));
        changed |= before != self.clip_tokens.len();
        let d = Config::default();
        for (port, def) in [
            (&mut self.relay_port, d.relay_port),
            (&mut self.tailscale_https_port, d.tailscale_https_port),
            (&mut self.lan_port, d.lan_port),
        ] {
            if *port < 1024 {
                *port = def;
                changed = true;
            }
        }
        changed
    }

    pub fn path(dir: &Path) -> PathBuf {
        dir.join(CONFIG_FILE)
    }

    /// Lê a config do diretório; cria uma nova (com token) se não existir.
    pub fn load_or_init(dir: &Path, default_name: &str) -> std::io::Result<Config> {
        ensure_private_dir(dir)?;
        let path = Self::path(dir);
        let mut cfg = match fs::read_to_string(&path) {
            Ok(s) => serde_json::from_str::<Config>(&s).unwrap_or_else(|_| {
                // arquivo corrompido: guarda uma cópia e recomeça
                let _ = fs::rename(&path, dir.join("config.json.bad"));
                Config::default()
            }),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Config::default(),
            Err(e) => return Err(e),
        };
        let portable = dir.join("writing.json");
        let bind_old_key = !cfg.writing_api_key.is_empty() && cfg.writing_api_key_base.is_empty() && !cfg.writing.api_base.is_empty();
        if bind_old_key { cfg.writing_api_key_base = cfg.writing.api_base.clone(); }
        if !portable.exists() {
            cfg.writing.save(dir)?;
        } else if let Ok(writing) = WritingServer::read(dir) {
            cfg.writing = writing;
        }
        if cfg.normalize(default_name) || bind_old_key || !path.exists() {
            cfg.save(dir)?;
        } else {
            set_private_file(&path)?;
        }
        Ok(cfg)
    }

    pub fn save(&self, dir: &Path) -> std::io::Result<()> {
        ensure_private_dir(dir)?;
        let json = serde_json::to_vec_pretty(self).expect("config serializável");
        write_private(&Self::path(dir), &json)
    }
}

/// Cria o diretório com 0700 (Unix).
pub fn ensure_private_dir(dir: &Path) -> std::io::Result<()> {
    fs::create_dir_all(dir)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(dir, fs::Permissions::from_mode(0o700))?;
    }
    Ok(())
}

pub fn set_private_file(path: &Path) -> std::io::Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(path, fs::Permissions::from_mode(0o600))?;
    }
    #[cfg(not(unix))]
    let _ = path;
    Ok(())
}

/// Escreve com 0600 desde a criação (arquivo temporário + rename, para nunca ficar pela metade).
pub fn write_private(path: &Path, data: &[u8]) -> std::io::Result<()> {
    let tmp = path.with_extension("tmp");
    let _ = fs::remove_file(&tmp);
    let mut opts = fs::OpenOptions::new();
    opts.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    let mut f = opts.open(&tmp)?;
    f.write_all(data)?;
    f.sync_all()?;
    drop(f);
    fs::rename(&tmp, path)?;
    set_private_file(path)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cria_com_token_e_permissao() {
        let dir = tempfile::tempdir().unwrap();
        let cfg_dir = dir.path().join("dita");
        let mut cfg = Config::load_or_init(&cfg_dir, "Mac do Teste").unwrap();
        assert_eq!(cfg.token.len(), 64);
        assert_eq!(cfg.device_name, "Mac do Teste");
        assert_eq!(cfg.relay_port, 3140);
        assert!(!cfg.menu_bar_only, "o padrão é ficar no Dock");
        cfg.menu_bar_only = true;
        cfg.save(&cfg_dir).unwrap();
        let again = Config::load_or_init(&cfg_dir, "Outro").unwrap();
        assert_eq!(again, cfg, "segunda leitura mantém token e nome");
        assert!(again.menu_bar_only, "a escolha de ficar só na barra de menu fica salva");
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = fs::metadata(Config::path(&cfg_dir)).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o600);
            let dmode = fs::metadata(&cfg_dir).unwrap().permissions().mode() & 0o777;
            assert_eq!(dmode, 0o700);
        }
    }

    #[test]
    fn corrige_valores_invalidos() {
        let dir = tempfile::tempdir().unwrap();
        fs::write(dir.path().join(CONFIG_FILE), r#"{"token":"abc","relayPort":80,"lanEnabled":true}"#).unwrap();
        let cfg = Config::load_or_init(dir.path(), "PC").unwrap();
        assert_eq!(cfg.token.len(), 64);
        assert_eq!(cfg.relay_port, 3140);
        assert!(cfg.lan_enabled, "campos válidos ficam");
        assert_eq!(cfg.tailscale_https_port, 8460, "campos ausentes viram o padrão");
        assert!(cfg.clip_sync, "área de transferência ligada por padrão (config antiga também)");
        assert!(!cfg.menu_bar_only, "config antiga continua mostrando o ícone no Dock");
        assert!(cfg.clip_tokens.is_empty());
    }

    #[test]
    fn arquivo_corrompido_recomeca() {
        let dir = tempfile::tempdir().unwrap();
        fs::write(dir.path().join(CONFIG_FILE), "{ não é json").unwrap();
        let cfg = Config::load_or_init(dir.path(), "PC").unwrap();
        assert_eq!(cfg.token.len(), 64);
        assert!(dir.path().join("config.json.bad").exists());
    }
}

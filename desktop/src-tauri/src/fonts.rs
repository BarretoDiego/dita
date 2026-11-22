//! Fontes das teclas para a prévia: o mesmo catálogo do Android (KeyFonts.kt), os mesmos arquivos do
//! github.com/google/fonts num commit fixo, com tamanho e SHA-256 conferidos antes de guardar.
//! Todas OFL (SIL Open Font License). Ficam em <config>/fonts/<id>.ttf.

use sha2::{Digest, Sha256};
use std::io::Read;
use std::path::Path;
use std::time::Duration;

/// Commit do github.com/google/fonts (o mesmo do Android): os arquivos nunca mudam embaixo do hash.
pub const COMMIT: &str = "06bfe0d62a98375cb09c942fa18e68bd32cff057";

pub struct CatalogFont {
    pub id: &'static str,
    pub path: &'static str,
    pub bytes: u64,
    pub sha256: &'static str,
}

/// As fontes que precisam ser baixadas (sistema e Bricolage não: uma é do aparelho, a outra vem no app).
pub const CATALOG: &[CatalogFont] = &[
    CatalogFont { id: "atkinson", path: "ofl/atkinsonhyperlegiblenext/AtkinsonHyperlegibleNext%5Bwght%5D.ttf", bytes: 114_552, sha256: "5a455d1cfa099b601ab70751bb9673e8fe1854dc4500c80e1a220d0d75e31745" },
    CatalogFont { id: "inter", path: "ofl/inter/Inter%5Bopsz%2Cwght%5D.ttf", bytes: 876_576, sha256: "29160a80ff49ddcab2c97711247e08b1fab27a484a329ce8b813d820dc559031" },
    CatalogFont { id: "lexend", path: "ofl/lexend/Lexend%5Bwght%5D.ttf", bytes: 175_756, sha256: "3add53e641fbc81da64da4bb254285e2831b52b029527bc0714e2b9610832ee6" },
    CatalogFont { id: "nunito", path: "ofl/nunito/Nunito%5Bwght%5D.ttf", bytes: 276_932, sha256: "bb55a5ca5c2042335b3991af27c4d0705d0ef41cac6164ac737fd8f2a1e85207" },
    CatalogFont { id: "jetbrains", path: "ofl/jetbrainsmono/JetBrainsMono%5Bwght%5D.ttf", bytes: 187_208, sha256: "48715a42ec242c21e9f02692891e147d022299a52e48d5e413e1a942193ffeda" },
    CatalogFont { id: "fraunces", path: "ofl/fraunces/Fraunces%5BSOFT%2CWONK%2Copsz%2Cwght%5D.ttf", bytes: 360_440, sha256: "177ff6c0f14e5550a3c624247cd1189611d4eb65d000b14944c63d967958abbb" },
];

pub fn url_of(f: &CatalogFont) -> String {
    format!("https://raw.githubusercontent.com/google/fonts/{COMMIT}/{}", f.path)
}

pub trait Fetch {
    /// Baixa no máximo `max` bytes de `url`.
    fn get(&self, url: &str, max: u64) -> Result<Vec<u8>, String>;
}

pub struct HttpFetch {
    agent: ureq::Agent,
}

impl HttpFetch {
    pub fn new() -> Self {
        let agent = ureq::Agent::config_builder().timeout_global(Some(Duration::from_secs(40))).max_redirects(0).user_agent("dita-desktop").build().into();
        HttpFetch { agent }
    }
}

impl Default for HttpFetch {
    fn default() -> Self {
        Self::new()
    }
}

impl Fetch for HttpFetch {
    fn get(&self, url: &str, max: u64) -> Result<Vec<u8>, String> {
        let r = self.agent.get(url).call().map_err(|e| format!("não consegui baixar a fonte: {e}"))?;
        let mut buf = Vec::new();
        r.into_body().into_reader().take(max + 1).read_to_end(&mut buf).map_err(|e| format!("não consegui baixar a fonte: {e}"))?;
        Ok(buf)
    }
}

fn verify(f: &CatalogFont, data: &[u8]) -> bool {
    data.len() as u64 == f.bytes && format!("{:x}", Sha256::digest(data)) == f.sha256
}

/// A fonte `id`: do disco se já está lá e confere; senão baixa, confere e guarda.
pub fn load(dir: &Path, id: &str, fetch: &dyn Fetch) -> Result<Vec<u8>, String> {
    let f = CATALOG.iter().find(|f| f.id == id).ok_or("Essa fonte não é do catálogo")?;
    let file = dir.join(format!("{}.ttf", f.id));
    if let Ok(data) = std::fs::read(&file) {
        if verify(f, &data) {
            return Ok(data);
        }
        let _ = std::fs::remove_file(&file);
    }
    let data = fetch.get(&url_of(f), f.bytes)?;
    if !verify(f, &data) {
        return Err("A fonte baixada não confere (tamanho ou SHA-256). Nada foi guardado.".into());
    }
    crate::config::ensure_private_dir(dir).map_err(|e| e.to_string())?;
    let tmp = file.with_extension("tmp");
    std::fs::write(&tmp, &data).map_err(|e| e.to_string())?;
    std::fs::rename(&tmp, &file).map_err(|e| e.to_string())?;
    Ok(data)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::Cell;

    /// O catálogo daqui é o mesmo do Android (ids, arquivos, tamanhos e hashes).
    #[test]
    fn catalogo_igual_ao_do_android() {
        let kt = include_str!("../../../android/app/src/main/java/dev/barreto/voicekeyboard/KeyFonts.kt");
        assert!(kt.contains(COMMIT), "commit do google/fonts diferente do Android");
        for f in CATALOG {
            let at = kt.find(&format!("\"{}\"", f.path)).unwrap_or_else(|| panic!("{} não está no KeyFonts.kt", f.path));
            let around = &kt[at.saturating_sub(200)..(at + 300).min(kt.len())];
            assert!(around.contains(&format!("\"{}\"", f.id)), "id {} não bate", f.id);
            let size = f.bytes.to_string();
            let size_kt = format!("{}_{}", &size[..size.len() - 3], &size[size.len() - 3..]);
            assert!(around.contains(&size_kt), "tamanho de {} não bate ({size_kt})", f.id);
            assert!(around.contains(f.sha256), "SHA-256 de {} não bate", f.id);
        }
        let n_kt = kt.matches("ofl/").count();
        assert_eq!(n_kt, CATALOG.len(), "o Android tem fontes que o desktop não conhece");
    }

    struct Fake {
        data: Vec<u8>,
        calls: Cell<u32>,
    }
    impl Fetch for Fake {
        fn get(&self, _url: &str, max: u64) -> Result<Vec<u8>, String> {
            self.calls.set(self.calls.get() + 1);
            Ok(self.data.iter().take(max as usize + 1).copied().collect())
        }
    }

    /// Rede de verdade (só um GET no GitHub): `cargo test -- --ignored baixa_de_verdade`.
    #[test]
    #[ignore]
    fn baixa_de_verdade() {
        let dir = tempfile::tempdir().unwrap();
        let data = load(dir.path(), "atkinson", &HttpFetch::new()).unwrap();
        assert_eq!(data.len() as u64, 114_552);
        assert!(dir.path().join("atkinson.ttf").exists());
    }

    #[test]
    fn so_guarda_o_que_confere_e_depois_usa_o_disco() {
        let dir = tempfile::tempdir().unwrap();
        let bad = Fake { data: vec![0; 114_552], calls: Cell::new(0) };
        assert!(load(dir.path(), "atkinson", &bad).unwrap_err().contains("não confere"));
        assert!(!dir.path().join("atkinson.ttf").exists(), "nada guardado");
        assert!(load(dir.path(), "../../etc/passwd", &bad).is_err());
        assert!(load(dir.path(), "system", &bad).is_err(), "sistema e Bricolage não se baixam");
        // Um arquivo certo no disco é usado sem rede; um corrompido é apagado e baixado de novo.
        std::fs::write(dir.path().join("atkinson.ttf"), b"corrompido").unwrap();
        assert!(load(dir.path(), "atkinson", &bad).is_err());
        assert!(!dir.path().join("atkinson.ttf").exists());
        assert_eq!(bad.calls.get(), 2);
        assert!(url_of(&CATALOG[0]).starts_with(&format!("https://raw.githubusercontent.com/google/fonts/{COMMIT}/ofl/")));
    }
}

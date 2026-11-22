//! Token do relay e máscara de segredos nos logs.

use regex::Regex;
use std::sync::OnceLock;

/// 32 bytes aleatórios do sistema, em hex minúsculo (64 caracteres).
pub fn generate_token() -> String {
    let mut bytes = [0u8; 32];
    getrandom::fill(&mut bytes).expect("gerador aleatório do sistema indisponível");
    to_hex(&bytes)
}

pub fn to_hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0f) as usize] as char);
    }
    out
}

pub fn is_valid_token(t: &str) -> bool {
    t.len() >= 32 && t.bytes().all(|b| b.is_ascii_hexdigit())
}

const MASK: &str = "••••";

fn patterns() -> &'static [Regex] {
    static P: OnceLock<Vec<Regex>> = OnceLock::new();
    P.get_or_init(|| {
        [
            // Authorization: Bearer <qualquer coisa>
            r"(?i)(bearer\s+)[^\s,;'\x22]+",
            // tokens no formato JWT (OAuth do ChatGPT/Claude)
            r"eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}",
            // chaves conhecidas: Anthropic/OpenAI (sk-...), Google AI Studio (AIza...)
            r"sk-[A-Za-z0-9_-]{16,}",
            r"AIza[0-9A-Za-z_-]{20,}",
            // sequências hex longas (formato do token do relay)
            r"\b[0-9a-fA-F]{32,}\b",
            // token=/pair=/secret= em URLs e JSON (inclusive o payload de pareamento)
            r#"(?i)((?:token|pair|secret)["']?\s*[=:]\s*["']?)[^&\s'",}]+"#,
        ]
        .iter()
        .map(|p| Regex::new(p).expect("regex válida"))
        .collect()
    })
}

/// Remove segredos de uma linha de log: os segredos conhecidos e tudo que parece token.
pub fn mask_secrets(line: &str, known: &[&str]) -> String {
    let mut out = line.to_string();
    for s in known {
        if s.len() >= 8 {
            out = out.replace(s, MASK);
        }
    }
    for (i, re) in patterns().iter().enumerate() {
        out = match i {
            0 | 5 => re.replace_all(&out, format!("${{1}}{MASK}")).into_owned(),
            _ => re.replace_all(&out, MASK).into_owned(),
        };
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn token_tem_64_hex_e_muda() {
        let a = generate_token();
        let b = generate_token();
        assert_eq!(a.len(), 64);
        assert!(is_valid_token(&a));
        assert_ne!(a, b);
        assert!(!is_valid_token("curto"));
        assert!(!is_valid_token(&"z".repeat(64)));
    }

    #[test]
    fn hex() {
        assert_eq!(to_hex(&[0, 1, 0xab, 0xff]), "0001abff");
    }

    #[test]
    fn mascara_tokens() {
        let token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        let line = format!("{{\"msg\":\"x\",\"auth\":\"Bearer {token}\"}}");
        let m = mask_secrets(&line, &[token]);
        assert!(!m.contains(token));
        assert!(m.contains("Bearer ••••"));

        let m = mask_secrets("Authorization: bearer abc.def-ghi", &[]);
        assert_eq!(m, "Authorization: bearer ••••");

        let jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U";
        assert_eq!(mask_secrets(&format!("token {jwt} fim"), &[]), "token •••• fim");
        assert_eq!(mask_secrets("key=AIzaSyA1234567890abcdefghijklmn ok", &[]), "key=•••• ok");
        assert_eq!(mask_secrets("sk-ant-oat01-abcdefghijklmnop", &[]), "••••");
        assert_eq!(
            mask_secrets("dita://pair?v=2&pair=segredo&url=x", &[]),
            "dita://pair?v=2&pair=••••&url=x"
        );
        assert_eq!(mask_secrets(r#"{"token":"abc","status":"approved"}"#, &[]), r#"{"token":"••••","status":"approved"}"#);
        assert_eq!(mask_secrets("GET /v1/pair/claim/x?secret=abc", &[]), "GET /v1/pair/claim/x?secret=••••");
        // segredo conhecido que não parece token também some
        assert_eq!(mask_secrets("a minha-chave-curta b", &["minha-chave-curta"]), "a •••• b");
        // linha comum fica intacta
        let ok = r#"{"level":"info","msg":"transcrição","provider":"claude","audioMs":5000}"#;
        assert_eq!(mask_secrets(ok, &[]), ok);
    }
}

//! Certificado autoassinado da rede local. O celular não confia em CA: fixa o SHA-256 do DER (campo `fp` do QR).

use crate::config::{ensure_private_dir, write_private};
use crate::secrets::to_hex;
use base64::Engine;
use rcgen::{CertificateParams, DistinguishedName, DnType, ExtendedKeyUsagePurpose, KeyPair, KeyUsagePurpose, SanType};
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::fs;
use std::net::IpAddr;
use std::path::{Path, PathBuf};

pub const CERT_FILE: &str = "lan-cert.pem";
pub const KEY_FILE: &str = "lan-key.pem";

#[derive(Serialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct CertInfo {
    pub cert_path: PathBuf,
    pub key_path: PathBuf,
    /// SHA-256 do DER do certificado folha, hex minúsculo sem ":".
    pub fingerprint: String,
}

/// SHA-256 do DER, no formato do contrato de pareamento.
pub fn fingerprint_der(der: &[u8]) -> String {
    to_hex(&Sha256::digest(der))
}

/// Extrai o primeiro certificado de um PEM e devolve o DER.
pub fn pem_to_der(pem: &str) -> Option<Vec<u8>> {
    let begin = "-----BEGIN CERTIFICATE-----";
    let end = "-----END CERTIFICATE-----";
    let start = pem.find(begin)? + begin.len();
    let stop = start + pem[start..].find(end)?;
    let b64: String = pem[start..stop].chars().filter(|c| !c.is_whitespace()).collect();
    base64::engine::general_purpose::STANDARD.decode(b64).ok()
}

pub fn fingerprint_pem(pem: &str) -> Option<String> {
    pem_to_der(pem).map(|der| fingerprint_der(&der))
}

/// Gera certificado + chave (ECDSA P-256) com SANs para os IPs da rede local, o nome do computador e localhost.
pub fn generate(common_name: &str, hostnames: &[String], ips: &[IpAddr]) -> Result<(String, String), rcgen::Error> {
    let key = KeyPair::generate()?;
    let mut params = CertificateParams::default();
    let mut dn = DistinguishedName::new();
    dn.push(DnType::CommonName, common_name);
    dn.push(DnType::OrganizationName, "Dita Desktop");
    params.distinguished_name = dn;
    let mut sans: Vec<SanType> = Vec::new();
    let mut names: Vec<String> = vec!["localhost".into()];
    for h in hostnames {
        let h = h.trim().trim_end_matches('.').to_lowercase();
        if !h.is_empty() && !names.contains(&h) && h.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '.') {
            names.push(h);
        }
    }
    for n in names {
        sans.push(SanType::DnsName(n.try_into()?));
    }
    let mut all_ips: Vec<IpAddr> = vec!["127.0.0.1".parse().unwrap()];
    for ip in ips {
        if !all_ips.contains(ip) {
            all_ips.push(*ip);
        }
    }
    sans.extend(all_ips.into_iter().map(SanType::IpAddress));
    params.subject_alt_names = sans;
    params.not_before = rcgen::date_time_ymd(2025, 1, 1);
    params.not_after = rcgen::date_time_ymd(2049, 12, 31);
    params.key_usages = vec![KeyUsagePurpose::DigitalSignature];
    params.extended_key_usages = vec![ExtendedKeyUsagePurpose::ServerAuth];
    let cert = params.self_signed(&key)?;
    Ok((cert.pem(), key.serialize_pem()))
}

/// Usa o certificado salvo; gera um novo só se faltar ou estiver ilegível
/// (trocar o certificado muda o `fp` e obriga a parear de novo).
pub fn ensure(dir: &Path, common_name: &str, hostnames: &[String], ips: &[IpAddr]) -> Result<CertInfo, String> {
    ensure_private_dir(dir).map_err(|e| e.to_string())?;
    let cert_path = dir.join(CERT_FILE);
    let key_path = dir.join(KEY_FILE);
    if let (Ok(pem), true) = (fs::read_to_string(&cert_path), key_path.exists()) {
        if let Some(fingerprint) = fingerprint_pem(&pem) {
            return Ok(CertInfo { cert_path, key_path, fingerprint });
        }
    }
    regenerate(dir, common_name, hostnames, ips)
}

pub fn regenerate(dir: &Path, common_name: &str, hostnames: &[String], ips: &[IpAddr]) -> Result<CertInfo, String> {
    ensure_private_dir(dir).map_err(|e| e.to_string())?;
    let (cert_pem, key_pem) = generate(common_name, hostnames, ips).map_err(|e| format!("falha ao gerar certificado: {e}"))?;
    let cert_path = dir.join(CERT_FILE);
    let key_path = dir.join(KEY_FILE);
    write_private(&key_path, key_pem.as_bytes()).map_err(|e| e.to_string())?;
    write_private(&cert_path, cert_pem.as_bytes()).map_err(|e| e.to_string())?;
    let fingerprint = fingerprint_pem(&cert_pem).ok_or("certificado gerado ilegível")?;
    Ok(CertInfo { cert_path, key_path, fingerprint })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fingerprint_de_der_conhecido() {
        // SHA-256 de "abc"
        assert_eq!(
            fingerprint_der(b"abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
    }

    #[test]
    fn gera_e_reaproveita() {
        let dir = tempfile::tempdir().unwrap();
        let ip: IpAddr = "192.168.1.20".parse().unwrap();
        let a = ensure(dir.path(), "Dita Desktop (teste)", &["meu-mac.local".into()], &[ip]).unwrap();
        assert_eq!(a.fingerprint.len(), 64);
        assert!(a.fingerprint.chars().all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase()));
        let pem = fs::read_to_string(&a.cert_path).unwrap();
        let der = pem_to_der(&pem).unwrap();
        assert_eq!(fingerprint_der(&der), a.fingerprint);
        // o DER contém o IP 192.168.1.20 como SAN (bytes c0 a8 01 14)
        assert!(der.windows(4).any(|w| w == [192, 168, 1, 20]));
        assert!(fs::read_to_string(&a.key_path).unwrap().contains("PRIVATE KEY"));
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            for p in [&a.cert_path, &a.key_path] {
                assert_eq!(fs::metadata(p).unwrap().permissions().mode() & 0o777, 0o600);
            }
        }
        let b = ensure(dir.path(), "outro", &[], &[]).unwrap();
        assert_eq!(a.fingerprint, b.fingerprint, "não troca o certificado à toa");
        let c = regenerate(dir.path(), "outro", &[], &[]).unwrap();
        assert_ne!(a.fingerprint, c.fingerprint);
    }

    #[test]
    fn pem_invalido() {
        assert!(pem_to_der("nada").is_none());
        assert!(fingerprint_pem("-----BEGIN CERTIFICATE-----\n@@@\n-----END CERTIFICATE-----").is_none());
    }
}

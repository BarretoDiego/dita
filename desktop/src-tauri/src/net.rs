//! IPs da rede local para o modo LAN.

use std::net::{IpAddr, Ipv4Addr};

/// Interface e IP elegíveis para a URL de rede local: IPv4 privado, fora de VPN/containers/Tailscale.
pub fn is_lan_candidate(iface: &str, ip: &IpAddr) -> bool {
    let IpAddr::V4(v4) = ip else { return false };
    let name = iface.to_lowercase();
    const SKIP: [&str; 10] = ["docker", "br-", "veth", "vmnet", "utun", "tailscale", "virbr", "vboxnet", "zt", "wg"];
    if SKIP.iter().any(|p| name.starts_with(p)) || name.contains("vethernet") {
        return false;
    }
    if v4.is_loopback() || v4.is_link_local() || is_cgnat(v4) {
        return false;
    }
    v4.is_private()
}

/// 100.64.0.0/10: faixa usada pela Tailscale (não é rede local).
fn is_cgnat(v4: &Ipv4Addr) -> bool {
    let o = v4.octets();
    o[0] == 100 && (o[1] & 0b1100_0000) == 64
}

/// Prefere 192.168.x, depois 10.x, depois 172.16-31.x.
fn rank(ip: &IpAddr) -> u8 {
    match ip {
        IpAddr::V4(v4) => match v4.octets()[0] {
            192 => 0,
            10 => 1,
            _ => 2,
        },
        _ => 9,
    }
}

pub fn pick_lan_ips(candidates: Vec<(String, IpAddr)>) -> Vec<IpAddr> {
    let mut ips: Vec<IpAddr> = candidates
        .into_iter()
        .filter(|(n, ip)| is_lan_candidate(n, ip))
        .map(|(_, ip)| ip)
        .collect();
    ips.sort_by_key(rank);
    ips.dedup();
    ips.truncate(3);
    ips
}

pub fn lan_ips() -> Vec<IpAddr> {
    let list = if_addrs::get_if_addrs()
        .map(|v| v.into_iter().map(|i| (i.name.clone(), i.ip())).collect())
        .unwrap_or_default();
    pick_lan_ips(list)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ip(s: &str) -> IpAddr {
        s.parse().unwrap()
    }

    #[test]
    fn filtra_e_ordena() {
        let got = pick_lan_ips(vec![
            ("lo0".into(), ip("127.0.0.1")),
            ("utun4".into(), ip("100.101.102.103")),
            ("en0".into(), ip("100.64.1.1")),
            ("docker0".into(), ip("172.17.0.1")),
            ("en7".into(), ip("10.0.0.5")),
            ("en0".into(), ip("192.168.0.12")),
            ("en0".into(), ip("fe80::1")),
            ("en1".into(), ip("169.254.3.3")),
            ("en2".into(), ip("8.8.8.8")),
            ("vEthernet (WSL)".into(), ip("172.20.0.1")),
        ]);
        assert_eq!(got, vec![ip("192.168.0.12"), ip("10.0.0.5")]);
    }
}

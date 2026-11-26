//! Stable Tailscale identity of an Android peer (relay/src/tailnet-device.ts).
//! `whois` also knows advertised subnets, so the node's own address must match.

use std::time::Duration;

use serde_json::Value;

use crate::proc::Exec;

pub async fn resolve_android(ip: String) -> Option<String> {
    let bin = std::env::var("DITA_TAILSCALE_BIN")
        .ok()
        .filter(|b| !b.is_empty())
        .unwrap_or_else(|| "tailscale".into());
    let mut exec = Exec::new(bin, ["whois", "--json", ip.as_str()]);
    exec.timeout = Some(Duration::from_secs(2));
    exec.max_buffer = 512 * 1024;
    let out = exec.run().await;
    if out.failure.is_some() {
        return None;
    }
    let v: Value = serde_json::from_slice(&out.stdout).ok()?;
    let node = v.get("Node")?;
    let address = format!("{ip}{}", if ip.contains(':') { "/128" } else { "/32" });
    let android = node.pointer("/Hostinfo/OS").and_then(Value::as_str) == Some("android");
    let owns = node
        .get("Addresses")
        .and_then(Value::as_array)
        .is_some_and(|a| a.iter().any(|x| x.as_str() == Some(address.as_str())));
    let id = node
        .get("StableID")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())?;
    (android && owns).then(|| id.to_owned())
}

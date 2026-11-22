import { execFile } from 'node:child_process';
import { promisify } from 'node:util';

const exec = promisify(execFile);

/** O endereço já foi validado. whois também conhece sub-redes anunciadas, por isso
 * conferimos o endereço próprio do nó antes de guardar a identidade estável. */
export async function resolveAndroid(ip: string): Promise<string | undefined> {
  const { stdout } = await exec(process.env.DITA_TAILSCALE_BIN || 'tailscale', ['whois', '--json', ip], {
    timeout: 2000, maxBuffer: 512 * 1024, windowsHide: true,
  });
  const { Node: node } = JSON.parse(stdout);
  const address = ip + (ip.includes(':') ? '/128' : '/32');
  if (node?.Hostinfo?.OS === 'android' && node.Addresses?.includes(address) && typeof node.StableID === 'string') {
    return node.StableID || undefined;
  }
}

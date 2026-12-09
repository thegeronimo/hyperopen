import { keccak_256 } from "@noble/hashes/sha3.js";
import { secp256k1 } from "@noble/curves/secp256k1.js";
import { encode } from "@msgpack/msgpack";

const textEncoder = new TextEncoder();
const ZERO_ADDRESS = "0x0000000000000000000000000000000000000000";
const L1_DOMAIN = { name: "Exchange", version: "1", chainId: 1337, verifyingContract: ZERO_ADDRESS };

export function strip0x(hex) {
  return hex.startsWith("0x") || hex.startsWith("0X") ? hex.slice(2) : hex;
}

export function hexToBytes(hex) {
  const clean = strip0x(hex);
  if (clean.length % 2 !== 0 || /[^0-9a-fA-F]/.test(clean)) {
    throw new Error(`invalid hex: ${hex}`);
  }
  const out = new Uint8Array(clean.length / 2);
  for (let i = 0; i < out.length; i += 1) {
    out[i] = parseInt(clean.slice(i * 2, i * 2 + 2), 16);
  }
  return out;
}

export function bytesToHex(bytes) {
  return "0x" + Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
}

function concatBytes(...parts) {
  const total = parts.reduce((sum, p) => sum + p.length, 0);
  const out = new Uint8Array(total);
  let offset = 0;
  for (const p of parts) {
    out.set(p, offset);
    offset += p.length;
  }
  return out;
}

function u64BigEndian(value) {
  const out = new Uint8Array(8);
  new DataView(out.buffer).setBigUint64(0, BigInt(value), false);
  return out;
}

function uint256(value) {
  const out = new Uint8Array(32);
  let v = BigInt(value);
  for (let i = 31; i >= 0; i -= 1) {
    out[i] = Number(v & 0xffn);
    v >>= 8n;
  }
  return out;
}

function addressWord(address) {
  const bytes = hexToBytes(address);
  if (bytes.length !== 20) throw new Error(`invalid address: ${address}`);
  return concatBytes(new Uint8Array(12), bytes);
}

function keccakText(text) {
  return keccak_256(textEncoder.encode(text));
}

export function isAddress(value) {
  return typeof value === "string" && /^0x[0-9a-fA-F]{40}$/.test(value);
}

export function connectionId(action, nonce, { vaultAddress, expiresAfter } = {}) {
  const hasVault = typeof vaultAddress === "string" && vaultAddress.trim() !== "";
  const parts = [
    encode(action),
    u64BigEndian(nonce),
    Uint8Array.of(hasVault ? 1 : 0),
  ];
  if (hasVault) {
    const vaultBytes = hexToBytes(vaultAddress);
    if (vaultBytes.length !== 20) throw new Error(`invalid vault address: ${vaultAddress}`);
    parts.push(vaultBytes);
  }
  if (expiresAfter !== undefined && expiresAfter !== null) {
    parts.push(Uint8Array.of(0), u64BigEndian(expiresAfter));
  }
  return keccak_256(concatBytes(...parts));
}

function domainSeparator() {
  return keccak_256(
    concatBytes(
      keccakText("EIP712Domain(string name,string version,uint256 chainId,address verifyingContract)"),
      keccakText(L1_DOMAIN.name),
      keccakText(L1_DOMAIN.version),
      uint256(L1_DOMAIN.chainId),
      addressWord(L1_DOMAIN.verifyingContract),
    ),
  );
}

function agentStructHash(source, connectionIdBytes) {
  return keccak_256(
    concatBytes(keccakText("Agent(string source,bytes32 connectionId)"), keccakText(source), connectionIdBytes),
  );
}

export function agentDigest(connectionIdBytes, isMainnet = true) {
  return keccak_256(
    concatBytes(Uint8Array.of(0x19, 0x01), domainSeparator(), agentStructHash(isMainnet ? "a" : "b", connectionIdBytes)),
  );
}

export function signDigest(digest, privateKeyHex) {
  const recovered = secp256k1.sign(digest, hexToBytes(privateKeyHex), { prehash: false, format: "recovered" });
  const signature = secp256k1.Signature.fromBytes(recovered, "recovered");
  return {
    r: "0x" + signature.r.toString(16).padStart(64, "0"),
    s: "0x" + signature.s.toString(16).padStart(64, "0"),
    v: 27 + signature.recovery,
  };
}

export function signL1Action(action, nonce, privateKeyHex, { vaultAddress, expiresAfter, isMainnet = true } = {}) {
  const cid = connectionId(action, nonce, { vaultAddress, expiresAfter });
  return signDigest(agentDigest(cid, isMainnet), privateKeyHex);
}

export function addressOfPrivateKey(privateKeyHex) {
  const publicKey = secp256k1.getPublicKey(hexToBytes(privateKeyHex), false);
  return bytesToHex(keccak_256(publicKey.slice(1)).slice(12));
}

export function cloidFor(text) {
  return bytesToHex(keccak_256(textEncoder.encode(text)).slice(0, 16));
}

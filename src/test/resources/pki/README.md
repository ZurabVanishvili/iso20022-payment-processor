# TEST-ONLY-DO-NOT-USE-IN-PRODUCTION

Every private key in this directory is committed to a public repository. They are worthless
by construction and exist only so the test suite is deterministic and offline.

Regenerate with `./scripts/generate-test-pki.sh`. Keystore password: `test-only-password`.

| File | Purpose |
|---|---|
| `ca.p12` | Root CA that issues the signing certificates |
| `trust-anchors.pem` | The root certificate alone - what the service loads as its trust anchor set |
| `signer.p12` | Valid end-entity key and chain |
| `expired-signer.p12` | Chains to the root, but its validity window closed - proves `certificate-expired` |
| `untrusted-signer.p12` | Self-signed - proves a valid signature from an unknown issuer is rejected as `certificate-untrusted`, NOT as `signature-invalid` |

The last two are the point. A cryptographically perfect signature proves possession of a
private key and nothing about who holds it; conflating the two is the default-on vulnerability
in almost every published XMLDSig example.

#!/usr/bin/env bash
# Regenerates the TEST-ONLY PKI under src/test/resources/pki/.
#
#   ./scripts/generate-test-pki.sh
#
# Everything it produces is committed, so the test suite is deterministic and needs no
# network, no openssl and no BouncyCastle - only the JDK's own keytool.
#
# EVERY KEY HERE IS PUBLIC AND WORTHLESS. The subject names say so out loud, because a
# private key in a public repository that does not announce itself is an incident waiting
# to be reported by a stranger.
#
# What it produces, and why each one exists:
#
#   ca.p12               root CA. Signs the good and the expired end-entity certificates.
#   trust-anchors.pem    the root certificate alone, in PEM. This is what the service loads
#                        as its trust anchor set (ADR 0004).
#   signer.p12           end-entity key + chain. Signs valid pain.001 fixtures.
#   expired-signer.p12   chains to the same root but its validity window closed. Proves
#                        certificate-expired is reported separately from certificate-untrusted.
#   untrusted-signer.p12 self-signed, chains to nothing we trust. Proves a cryptographically
#                        perfect signature from an unknown issuer is NOT authentication -
#                        the mistake this whole design exists to avoid.

set -euo pipefail

cd "$(dirname "$0")/.."
PKI_DIR="src/test/resources/pki"
PASS="test-only-password"
LABEL="TEST-ONLY-DO-NOT-USE-IN-PRODUCTION"

rm -rf "$PKI_DIR"
mkdir -p "$PKI_DIR"
cd "$PKI_DIR"

common="-keyalg RSA -keysize 2048 -storetype PKCS12 -storepass $PASS -keypass $PASS"

echo "1/5 root CA"
keytool -genkeypair $common \
    -alias root \
    -dname "CN=$LABEL Root CA, OU=Payments Reference Implementation, O=Nobody, C=XX" \
    -ext "bc:c=ca:true,pathlen:0" \
    -ext "ku:c=keyCertSign,cRLSign" \
    -validity 3650 \
    -keystore ca.p12

keytool -exportcert -rfc -alias root -keystore ca.p12 -storepass "$PASS" -file trust-anchors.pem

echo "2/5 signing key"
keytool -genkeypair $common \
    -alias signer \
    -dname "CN=$LABEL Signer, OU=Payments Reference Implementation, O=Nobody, C=XX" \
    -validity 3650 \
    -keystore signer.p12

echo "3/5 issuing the signing certificate from the root"
keytool -certreq -alias signer -keystore signer.p12 -storepass "$PASS" -file signer.csr
keytool -gencert -alias root -keystore ca.p12 -storepass "$PASS" \
    -infile signer.csr -outfile signer.crt \
    -validity 3650 \
    -ext "ku:c=digitalSignature,nonRepudiation" \
    -rfc
cat trust-anchors.pem signer.crt > signer-chain.pem
keytool -importcert -noprompt -alias root -file trust-anchors.pem -keystore signer.p12 -storepass "$PASS"
keytool -importcert -noprompt -alias signer -file signer-chain.pem -keystore signer.p12 -storepass "$PASS"

echo "4/5 expired signing key (chains to the root, validity window already closed)"
keytool -genkeypair $common \
    -alias expired-signer \
    -dname "CN=$LABEL Expired Signer, OU=Payments Reference Implementation, O=Nobody, C=XX" \
    -validity 3650 \
    -keystore expired-signer.p12
keytool -certreq -alias expired-signer -keystore expired-signer.p12 -storepass "$PASS" -file expired.csr
# -startdate 1000 days ago with 10 days of validity: trusted issuer, dead certificate.
keytool -gencert -alias root -keystore ca.p12 -storepass "$PASS" \
    -infile expired.csr -outfile expired-signer.crt \
    -startdate "-1000d" -validity 10 \
    -ext "ku:c=digitalSignature,nonRepudiation" \
    -rfc
cat trust-anchors.pem expired-signer.crt > expired-signer-chain.pem
keytool -importcert -noprompt -alias root -file trust-anchors.pem -keystore expired-signer.p12 -storepass "$PASS"
keytool -importcert -noprompt -alias expired-signer -file expired-signer-chain.pem -keystore expired-signer.p12 -storepass "$PASS"

echo "5/5 untrusted self-signed key (valid signature, unknown issuer)"
keytool -genkeypair $common \
    -alias untrusted-signer \
    -dname "CN=$LABEL Untrusted Signer, OU=Not Issued By Anyone We Trust, O=Nobody, C=XX" \
    -validity 3650 \
    -keystore untrusted-signer.p12

rm -f signer.csr expired.csr

cat > README.md <<'NOTICE'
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
NOTICE

echo
echo "Done. Contents of $PKI_DIR:"
ls -1

#!/usr/bin/env bash
# Regenerates every committed, pre-signed example document from the canonical test fixture.
#
#   ./scripts/sign-examples.sh
#
# Tests sign their fixtures at run time. The README example and the demo messages are sent by hand
# with curl, so they have to be committed already signed - and any edit to a signed file breaks its
# signature. They are therefore never edited: they are derived here from
# src/test/resources/fixtures/pain001/valid-two-payment-info.xml and signed with the TEST-ONLY key in
# src/test/resources/pki. Every value in them is synthetic.
#
# Needs JDK 21. Uses the Maven wrapper to compile the test signer and resolve its classpath.

set -euo pipefail
cd "$(dirname "$0")/.."

FIXTURE=src/test/resources/fixtures/pain001/valid-two-payment-info.xml
FIXTURE_MSG_ID=MSG-20260819-0001
DEMO_MSG_ID=DEMO-SEND-0001
WORK=target/sign-examples
rm -rf "$WORK" && mkdir -p "$WORK" demo/messages

./mvnw -B -q test-compile dependency:build-classpath \
    -Dmdep.outputFile="$WORK/classpath.txt" -Dmdep.includeScope=test

case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) SEP=';' ;;
    *) SEP=':' ;;
esac
CLASSPATH="target/test-classes${SEP}target/classes${SEP}$(cat "$WORK/classpath.txt")"

with_msg_id() {
    sed "s|<MsgId>$FIXTURE_MSG_ID</MsgId>|<MsgId>$1</MsgId>|" "$FIXTURE"
}

with_msg_id DEMO-0001 > "$WORK/readme-example.xml"
with_msg_id "$DEMO_MSG_ID" > "$WORK/01-valid.xml"
# Same MsgId, one amount changed: a validly signed document that reuses a reference.
with_msg_id "$DEMO_MSG_ID" | sed 's|>750.00<|>751.00<|' > "$WORK/03-conflict-same-msgid.xml"

java -cp "$CLASSPATH" dev.payments.iso20022.support.SignXmlFiles \
    "$WORK/readme-example.xml" src/test/resources/fixtures/pain001/signed-example.xml \
    "$WORK/01-valid.xml" demo/messages/01-valid.xml \
    "$WORK/03-conflict-same-msgid.xml" demo/messages/03-conflict-same-msgid.xml

# Byte-identical resubmission: what a client sends when it retries after a timeout.
cp demo/messages/01-valid.xml demo/messages/02-duplicate.xml

# Unsigned, and invalid twice over: a mandatory element removed and a code outside its enumeration.
# Schema validation runs before signature verification, so no signature is needed to reach it.
with_msg_id DEMO-INVALID-0001 \
    | sed '/<NbOfTxs>3<\/NbOfTxs>/d' \
    | sed '0,/<PmtMtd>TRF<\/PmtMtd>/s//<PmtMtd>NOPE<\/PmtMtd>/' \
    > demo/messages/04-invalid-xsd.xml

# Signed, then altered after signing: the amount no longer matches what was signed.
with_msg_id DEMO-TAMPERED-0001 > "$WORK/05-tampered.xml"
java -cp "$CLASSPATH" dev.payments.iso20022.support.SignXmlFiles \
    "$WORK/05-tampered.xml" demo/messages/05-tampered-signature.xml
sed -i 's|>750.00<|>7500.00<|' demo/messages/05-tampered-signature.xml

echo "Signed examples regenerated:"
ls -1 src/test/resources/fixtures/pain001/signed-example.xml demo/messages/*.xml

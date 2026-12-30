#!/usr/bin/env bash

# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# Regenerates the TLS test fixtures under test/org/apache/tomcat/util/net.
# The localhost and user1 certificates shipped with this tag expired in 2023
# and the test CA's private key is not in the repository, so a fresh CA and
# fresh leaf certificates are generated with the same subjects, aliases,
# key types and passwords the tests expect (see keystore-info.txt).
# The PKCS#12 intermediates use 3DES/SHA1 so JDK 11.0.11's keytool can read them.

set -euo pipefail

DIR=test/org/apache/tomcat/util/net
WORK=$(mktemp -d)
O="/C=US/ST=DE/L=Wilmington/O=The Apache Software Foundation/OU=Apache Tomcat PMC"
CA_SUBJ="/C=US/ST=MA/L=Wakefield/O=The Apache Software Foundation/OU=Apache Tomcat PMC/CN=Apache Tomcat Test CA"
SP=changeit

cd "$WORK"
cat > leaf.ext <<EOF
basicConstraints=CA:FALSE
subjectAltName=DNS:localhost,IP:127.0.0.1
EOF
cat > client.ext <<EOF
basicConstraints=CA:FALSE
EOF

cat > ca.ext <<EOF
basicConstraints=critical,CA:TRUE
keyUsage=critical,keyCertSign,cRLSign
subjectKeyIdentifier=hash
EOF

# CA, self-signed through an explicit extfile: "req -x509 -addext" would
# duplicate the default config's basicConstraints, and JDK 11.0.11 refuses
# to parse a certificate with a duplicate extension.
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out ca-key.pem
openssl req -new -key ca-key.pem -subj "$CA_SUBJ" -out ca.csr
openssl x509 -req -in ca.csr -signkey ca-key.pem -sha256 -days 3650 \
    -extfile ca.ext -out ca-cert.pem

sign() { # $1=name $2=subject $3=extfile
    openssl req -new -key "$1-key.pem" -subj "$2" -out "$1.csr"
    openssl x509 -req -in "$1.csr" -CA ca-cert.pem -CAkey ca-key.pem -CAcreateserial \
        -sha256 -days 3650 -extfile "$3" -out "$1-cert.pem"
}

# localhost RSA (PKCS#8 key, as shipped)
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out localhost-rsa-key.pem
sign localhost-rsa "$O/CN=localhost" leaf.ext

# localhost EC P-256 (traditional "EC PARAMETERS" + "EC PRIVATE KEY", as shipped)
openssl ecparam -name prime256v1 -genkey -out localhost-ec-key.pem
sign localhost-ec "$O/CN=localhost" leaf.ext

# user1 client certificate
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out user1-key.pem
sign user1 "$O/CN=user1" client.ext

tojks() { # $1=name $2=alias $3=keypass $4=out
    openssl pkcs12 -export -in "$1-cert.pem" -inkey "$1-key.pem" -certfile ca-cert.pem \
        -name "$2" -passout pass:$SP -out "$1.p12" \
        -keypbe PBE-SHA1-3DES -certpbe PBE-SHA1-3DES -macalg sha1
    rm -f "$4"
    keytool -importkeystore -noprompt -srckeystore "$1.p12" -srcstoretype PKCS12 \
        -srcstorepass $SP -srckeypass $SP -srcalias "$2" -destkeystore "$4" -deststoretype JKS \
        -deststorepass $SP -destkeypass "$3" -destalias "$2"
}

tojks localhost-rsa tomcat $SP localhost-rsa.jks
tojks localhost-rsa tomcat tomcatpass localhost-rsa-copy1.jks
tojks localhost-ec tomcat $SP localhost-ec.jks
tojks user1 user1 $SP user1.jks
rm -f ca.jks
keytool -importcert -noprompt -alias ca -file ca-cert.pem -keystore ca.jks \
    -storetype JKS -storepass $SP

cd - > /dev/null
cp "$WORK"/{ca-cert.pem,ca.jks,localhost-rsa-cert.pem,localhost-rsa-key.pem,localhost-rsa.jks,localhost-rsa-copy1.jks,localhost-ec-cert.pem,localhost-ec-key.pem,localhost-ec.jks,user1.jks} "$DIR"/
rm -rf "$WORK"
echo "Regenerated TLS test fixtures in $DIR:"
openssl x509 -in "$DIR/localhost-rsa-cert.pem" -noout -subject -enddate

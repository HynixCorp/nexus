#!/bin/sh
set -eu

out=$1
download() {
    project=$1 version=$2 build=$3 checksum=$4
    curl --fail --silent --show-error --location --retry 3 \
        "https://download.geysermc.org/v2/projects/$project/versions/$version/builds/$build/downloads/velocity" \
        -o "$out/$project.jar"
    printf '%s  %s\n' "$checksum" "$out/$project.jar" | sha256sum -c -
    chmod 0644 "$out/$project.jar"
}

download geyser 2.12.1 1317 ada4f3895f9503b5c60ec3b17661994670118313ed8a380dd726410c077eb84a
download floodgate 2.2.5 141 649835022de37ff09255fc626d4bfe7bc2a3b926d07b0dfaf1f51e12bf37001d

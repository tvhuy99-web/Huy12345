#!/usr/bin/env bash
# Robolectric 4.14.1: test runtime API 28 and resource loading API 35.
# Use official Maven Central endpoints or Google's Maven Central mirror.
set -euo pipefail
dir="${WINLATOR_ROBOLECTRIC_SDK_DIR:?Missing SDK directory}"
mkdir -p "$dir"
for version in 9-robolectric-4913185-2-i7 15-robolectric-12650502-i7; do
  name="android-all-instrumented-$version.jar"
  target="$dir/$name"
  if [ -s "$target" ] && [ -s "$target.sha256" ] && (cd "$dir" && sha256sum --status -c "$name.sha256"); then
    echo "Verified cached $name"
    continue
  fi
  rm -f "$target" "$target.sha256" "$target.part" "$target.sha1.part"
  relative="org/robolectric/android-all-instrumented/$version/$name"
  verified=false
  for repository in https://repo.maven.apache.org/maven2 https://maven-central.storage-download.googleapis.com/maven2 https://repo1.maven.org/maven2; do
    echo "Preparing $name from $repository"
    # Get the publisher checksum first, then the jar from the same source.
    if curl --fail --silent --show-error --location --retry 2 --retry-delay 5 --retry-max-time 45 --connect-timeout 15 --max-time 30 "$repository/$relative.sha1" -o "$target.sha1.part" &&
       curl --fail --silent --show-error --location --retry 2 --retry-delay 10 --retry-max-time 90 --connect-timeout 15 --max-time 180 "$repository/$relative" -o "$target.part"; then
      expected="$(awk 'NR==1 {print $1}' "$target.sha1.part" | tr -d '\r')"
      if [[ "$expected" =~ ^[a-fA-F0-9]{40}$ ]] &&
         printf '%s  %s\n' "$expected" "$target.part" | sha1sum --status -c - &&
         unzip -tq "$target.part" >/dev/null; then
        mv "$target.part" "$target"
        (cd "$dir" && sha256sum "$name" > "$name.sha256")
        verified=true
        break
      fi
      echo "::warning::SDK checksum or archive verification failed: $name"
    fi
    rm -f "$target.part" "$target.sha1.part"
  done
  rm -f "$target.part" "$target.sha1.part"
  if [ "$verified" != true ]; then
    echo "::error::Unable to obtain verified SDK $name from Maven Central"
    exit 1
  fi
done
echo 'Robolectric SDK preparation complete; tests will use the verified local jars.'

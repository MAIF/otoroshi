#!/usr/bin/env bash
# Uploads the signed artifacts staged by `sbt publishSigned` (a maven repository layout, in
# otoroshi/target/sonatype-staging/<version>) to the GitHub Packages maven registry of the repository.
#
# The files are uploaded as they are, so GitHub Packages and Maven Central serve the very same signed
# artifacts. GitHub Packages refuses to overwrite a file of a released version (409 Conflict).
#
# Reading a package from GitHub Packages needs a token, even for a public package: consumers have to
# declare https://maven.pkg.github.com/MAIF/otoroshi as a resolver with a (classic) personal access
# token holding the read:packages scope.
#
# usage: GITHUB_TOKEN=... bash publish-github-packages.sh <staging-dir>
# env: GITHUB_TOKEN (packages: write), GITHUB_REPOSITORY (default MAIF/otoroshi), GITHUB_ACTOR
set -euo pipefail

STAGING="${1:?usage: $0 <staging-dir>}"
REPOSITORY="https://maven.pkg.github.com/${GITHUB_REPOSITORY:-MAIF/otoroshi}"
USERNAME="${GITHUB_ACTOR:-otoroshi-bot-github-actions}"
TOKEN="${GITHUB_TOKEN:?GITHUB_TOKEN is required}"

if [ -z "$(ls -A "${STAGING}" 2>/dev/null)" ]; then
  echo "nothing staged in ${STAGING}" >&2
  exit 1
fi

cd "${STAGING}"
find . -type f -not -name 'maven-metadata*' | sed 's|^\./||' | sort | while read -r file; do
  echo "uploading ${file} to ${REPOSITORY}"
  curl --fail-with-body --silent --show-error \
    --user "${USERNAME}:${TOKEN}" \
    --upload-file "${file}" \
    "${REPOSITORY}/${file}"
  echo
done

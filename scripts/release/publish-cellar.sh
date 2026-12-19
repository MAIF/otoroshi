#!/usr/bin/env bash
# Uploads the signed artifacts staged by `sbt publishSigned` (a maven repository layout, in
# otoroshi/target/sonatype-staging/<version>) to a Clever Cloud Cellar bucket (S3 compatible). The
# bucket is served as a public maven repository, https://repository.cloud-apim.com, by an otoroshi
# route: GET and HEAD only, /fr/maif/ only and not stripped, Host header overridden, backend root
# /<bucket>/ (with the trailing slash: before 18.1.0 the root and an unstripped path are joined without
# a slash between them).
#
# - the files are uploaded as they are, so the bucket, GitHub Packages and Maven Central serve the very
#   same signed artifacts.
# - the pom of a version is uploaded last: its presence marks the version as published. A version whose
#   pom is already in the bucket is never uploaded again (a rebuilt jar would not match the published
#   checksums and signatures, and a release must not change), a version interrupted before its pom can
#   be uploaded again.
# - the maven-metadata.xml of each artifact (and its checksums) is rebuilt from the published versions
#   found in the bucket, so the bucket stays the source of truth.
# - artifacts get an immutable Cache-Control, maven-metadata.xml gets no-cache: the route forwards them.
#
# One time setup of the bucket: a policy granting s3:GetObject and s3:ListBucket to everyone (public
# read, and public listing so that a missing file answers 404 and not 403, which some build tools take
# as an error).
#
# usage: CELLAR_KEY_ID=... CELLAR_KEY_SECRET=... CELLAR_BUCKET=... bash publish-cellar.sh <staging-dir>
# env: CELLAR_KEY_ID, CELLAR_KEY_SECRET (keys of the cellar add-on), CELLAR_BUCKET (name of the bucket),
#      CELLAR_ENDPOINT (default https://cellar-c2.services.clever-cloud.com),
#      CELLAR_REGION (default us-east-1, only used to sign the requests). The variables of the add-on
#      (CELLAR_ADDON_KEY_ID, CELLAR_ADDON_KEY_SECRET, CELLAR_ADDON_HOST) are read too, so the script
#      also runs from a shell where the environment of the add-on is loaded.
set -euo pipefail

STAGING="${1:?usage: $0 <staging-dir>}"
KEY_ID="${CELLAR_KEY_ID:-${CELLAR_ADDON_KEY_ID:-}}"
KEY_SECRET="${CELLAR_KEY_SECRET:-${CELLAR_ADDON_KEY_SECRET:-}}"
: "${KEY_ID:?CELLAR_KEY_ID is required}" "${KEY_SECRET:?CELLAR_KEY_SECRET is required}"
BUCKET="${CELLAR_BUCKET:?CELLAR_BUCKET is required}"
ENDPOINT="${CELLAR_ENDPOINT:-https://${CELLAR_ADDON_HOST:-cellar-c2.services.clever-cloud.com}}"
REGION="${CELLAR_REGION:-us-east-1}"
IMMUTABLE="public, max-age=31536000, immutable"

# signed request to the bucket (path style access), the keys are kept out of the command line
s3() {
  curl --silent --show-error --aws-sigv4 "aws:amz:${REGION}:s3" \
    --config <(printf 'user = "%s:%s"\n' "${KEY_ID}" "${KEY_SECRET}") "$@"
}

content_type() {
  case "$1" in
    *.jar) echo "application/java-archive" ;;
    *.pom | *.xml) echo "application/xml" ;;
    *) echo "text/plain" ;;
  esac
}

# put <local file> <key> <cache control>
put() {
  local out
  echo "uploading ${2}"
  if ! out=$(s3 --fail-with-body --upload-file "$1" \
    -H "Content-Type: $(content_type "$2")" -H "Cache-Control: $3" \
    "${ENDPOINT}/${BUCKET}/$2"); then
    echo "${out}" >&2
    return 1
  fi
}

# exists <key>
exists() {
  local code
  code=$(s3 --head --output /dev/null --write-out '%{http_code}' "${ENDPOINT}/${BUCKET}/$1")
  case "${code}" in
    200) return 0 ;;
    404) return 1 ;;
    *)
      echo "unexpected status ${code} for HEAD ${1}" >&2
      exit 1
      ;;
  esac
}

# published_versions <artifact dir> <artifact id>: the versions of the bucket that have their pom,
# oldest first (a pre-release sorts before its release: 18.0.0-rc1 < 18.0.0)
published_versions() {
  local prefix="$1/" body version
  # query parameters in canonical (alphabetical) order, as the signature expects them
  body=$(s3 --fail-with-body "${ENDPOINT}/${BUCKET}?delimiter=%2F&list-type=2&prefix=${prefix//\//%2F}")
  if grep -q '<IsTruncated>true</IsTruncated>' <<<"${body}"; then
    echo "more than 1000 entries under ${prefix}, listing them page by page is not supported" >&2
    exit 1
  fi
  grep -o '<Prefix>[^<]*</Prefix>' <<<"${body}" | sed -e 's|^<Prefix>||' -e 's|</Prefix>$||' \
    | { grep -vxF "${prefix}" || true; } | sed -e "s|^${prefix}||" -e 's|/$||' \
    | while read -r version; do
      if exists "$1/${version}/$2-${version}.pom"; then echo "${version}"; fi
    done | sed 's/-/~/' | sort -V | sed 's/~/-/'
}

# metadata <group id> <artifact id> <versions, one per line, oldest first>
metadata() {
  local latest release version
  latest=$(tail -n 1 <<<"$3")
  release=$({ grep -v -- '-' <<<"$3" || true; } | tail -n 1)
  printf '<?xml version="1.0" encoding="UTF-8"?>\n<metadata>\n'
  printf '  <groupId>%s</groupId>\n  <artifactId>%s</artifactId>\n  <versioning>\n' "$1" "$2"
  printf '    <latest>%s</latest>\n' "${latest}"
  if [ -n "${release}" ]; then printf '    <release>%s</release>\n' "${release}"; fi
  printf '    <versions>\n'
  while read -r version; do printf '      <version>%s</version>\n' "${version}"; done <<<"$3"
  printf '    </versions>\n    <lastUpdated>%s</lastUpdated>\n' "$(date -u +%Y%m%d%H%M%S)"
  printf '  </versioning>\n</metadata>\n'
}

if [ -z "$(ls -A "${STAGING}" 2>/dev/null)" ]; then
  echo "nothing staged in ${STAGING}" >&2
  exit 1
fi

WORK=$(mktemp -d)
trap 'rm -rf "${WORK}"' EXIT
cd "${STAGING}"

ALREADY_PUBLISHED=0
# one pom per staged version: <group path>/<artifact id>/<version>/<artifact id>-<version>.pom
for pom in $(find . -type f -name '*.pom' | sed 's|^\./||' | sort); do
  version_dir=$(dirname "${pom}")
  artifact_dir=$(dirname "${version_dir}")
  artifact_id=$(basename "${artifact_dir}")
  group_id=$(dirname "${artifact_dir}" | tr '/' '.')

  if exists "${pom}"; then
    echo "::error::${version_dir} is already published in the ${BUCKET} bucket, a release is never uploaded twice" >&2
    ALREADY_PUBLISHED=1
  else
    find "${version_dir}" -type f -not -name 'maven-metadata*' -not -path "${pom}" | sort | while read -r file; do
      put "${file}" "${file}" "${IMMUTABLE}"
    done
    put "${pom}" "${pom}" "${IMMUTABLE}"
  fi

  # rebuilt even when the version was already there, to repair an upload interrupted after its pom
  versions=$(published_versions "${artifact_dir}" "${artifact_id}")
  metadata "${group_id}" "${artifact_id}" "${versions}" >"${WORK}/maven-metadata.xml"
  openssl dgst -md5 <"${WORK}/maven-metadata.xml" | awk '{ printf "%s", $NF }' >"${WORK}/maven-metadata.xml.md5"
  openssl dgst -sha1 <"${WORK}/maven-metadata.xml" | awk '{ printf "%s", $NF }' >"${WORK}/maven-metadata.xml.sha1"
  for file in maven-metadata.xml.md5 maven-metadata.xml.sha1 maven-metadata.xml; do
    put "${WORK}/${file}" "${artifact_dir}/${file}" "no-cache"
  done
  echo "${group_id}:${artifact_id} versions in the bucket: $(tr '\n' ' ' <<<"${versions}")"
done

exit "${ALREADY_PUBLISHED}"

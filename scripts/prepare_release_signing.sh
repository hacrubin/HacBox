#!/usr/bin/env bash
set -euo pipefail

# A fresh Actions runner generates a different debug key on every run.
# Never publish an APK when the persistent release key is unavailable.
for name in KEYSTORE_BASE64 KEYSTORE_PASSWORD KEY_ALIAS KEY_PASSWORD; do
  if [[ -z "${!name:-}" ]]; then
    echo "::error::Missing ${name}. Configure all four signing secrets with the same persistent keystore before publishing."
    exit 1
  fi
done

: "${RUNNER_TEMP:?RUNNER_TEMP is required}"
: "${GITHUB_ENV:?GITHUB_ENV is required}"
KEYSTORE_FILE="${RUNNER_TEMP}/release.jks"
umask 077
if ! printf '%s' "${KEYSTORE_BASE64}" | tr -d '\r\n ' | base64 --decode > "${KEYSTORE_FILE}"; then
  echo "::error::KEYSTORE_BASE64 is not a valid Base64-encoded keystore."
  exit 1
fi
if [[ ! -s "${KEYSTORE_FILE}" ]]; then
  echo "::error::Decoded release keystore is empty."
  exit 1
fi

# Fail before the native/Android build if the keystore or alias is invalid.
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PIN_FILE="${REPO_ROOT}/release-signing-certificate.sha256"
ACTUAL_CERTIFICATE="$(keytool -exportcert -keystore "${KEYSTORE_FILE}" \
  -storepass:env KEYSTORE_PASSWORD -alias "${KEY_ALIAS}" | sha256sum | awk '{print $1}')"
if [[ -s "${PIN_FILE}" ]]; then
  EXPECTED_CERTIFICATE="$(tr -d '\r\n ' < "${PIN_FILE}")"
  if [[ -n "${EXPECTED_CERTIFICATE}" && "${ACTUAL_CERTIFICATE}" != "${EXPECTED_CERTIFICATE}" ]]; then
    echo "::error::Signing certificate differs from release-signing-certificate.sha256. Use the existing release key to preserve upgrade compatibility."
    exit 1
  fi
fi
echo "KEYSTORE_PATH=${KEYSTORE_FILE}" >> "${GITHUB_ENV}"
echo "RELEASE_CERTIFICATE_SHA256=${ACTUAL_CERTIFICATE}" >> "${GITHUB_ENV}"
echo "Configured persistent release keystore."
echo "Release certificate SHA-256: ${ACTUAL_CERTIFICATE}"

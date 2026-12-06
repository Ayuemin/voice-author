#!/usr/bin/env bash
set -euo pipefail
out=build/vendor/sherpa-onnx.aar
mkdir -p "$(dirname "$out")"
tmp=$(mktemp "${out}.XXXXXX")
trap 'rm -f -- "$tmp"' EXIT
curl --fail --show-error --silent --location --retry 3 --max-time 180 \
  https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-static-link-onnxruntime-2.0.3.aar \
  -o "$tmp"
printf '%s  %s\n' 7744a3a8f08f017d59c2d8ed8d9b700345561f5abe9f4e06dc6eaef3a0b977b4 "$tmp" | sha256sum --check
mv -- "$tmp" "$out"

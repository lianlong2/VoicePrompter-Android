#!/usr/bin/env bash
set -euo pipefail
mkdir -p app/libs app/src/main/assets/model

echo "[1/2] 下载 Sherpa-ONNX Android AAR (v2.0.3)..."
curl -fSL -o app/libs/sherpa-onnx-2.0.3.aar \
  https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-2.0.3.aar

echo "[2/2] 下载 14M 超轻量中文流式识别模型..."
curl -fSL -o /tmp/zh-14m.tar.bz2 \
  https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23.tar.bz2
tar -xjf /tmp/zh-14m.tar.bz2 -C /tmp/

cp /tmp/sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23/encoder-epoch-99-avg-1.int8.onnx app/src/main/assets/model/
cp /tmp/sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23/decoder-epoch-99-avg-1.onnx app/src/main/assets/model/
cp /tmp/sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23/joiner-epoch-99-avg-1.int8.onnx app/src/main/assets/model/
cp /tmp/sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23/tokens.txt app/src/main/assets/model/

echo "完成！现在可以直接用 Android Studio 打开项目并 Build APK。"

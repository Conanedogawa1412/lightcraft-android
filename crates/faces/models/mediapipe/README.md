# MediaPipe Face Landmarker, converted to ONNX

Built into the app (never downloaded): they find faces and the 478 points of a face, irises included, for the red eye tool.

| File | From | Size |
|---|---|---|
| `face_detector.onnx` | `face_detector.tflite` (BlazeFace short range, 128 × 128 input) | 290 KB |
| `face_landmarks.onnx` | `face_landmarks_detector.tflite` (478 points with irises, 256 × 256 input) | 2.45 MB |

- Source: `https://storage.googleapis.com/mediapipe-models/face_landmarker/face_landmarker/float16/latest/face_landmarker.task`
  (sha256 `64184e229b263107bc2b804c6625db1341ff2bb731874b0bcc2fe6544e0bc9ff`), a zip holding both `.tflite` files
  (detector sha256 `b4578f35940bf5a1a655214a1cce5cab13eba73c1297cd78e1a04c2380b0152f`,
  landmarks sha256 `c7d54204ce0448474c7f3fa9af494787c0965cbdd6f20fc72867e43046bd43d5`).
- Licence: Apache License 2.0 (`LICENSE`, from the MediaPipe repository), © Google LLC.
- Converted by `tools/mediapipe/tfl2onnx.py` (TFLite NHWC → ONNX NCHW, opset 13): convolutions, depthwise convolutions,
  PReLU, Add, MaxPool, Sigmoid; a channel `PAD` becomes an exact 1 × 1 convolution; weights stay float16 (they are
  float16 in the original) behind `Cast` nodes, widened when LightCraft loads them. The detector stops at its four
  heads (no reshape or concatenation): `lightcraft_faces::mediapipe` decodes them.
- Checked against LiteRT (`ai-edge-litert` 2.4.1) on photos: largest difference 6 × 10⁻⁴ (detector scores),
  2 × 10⁻⁴ (landmarks, in 256-pixel units).

Changes from the originals: the conversion above only (same weights, same outputs).

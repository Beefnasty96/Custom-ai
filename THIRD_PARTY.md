# Third-party work

- **Picture making** (`app/src/main/kotlin/app/contained/pictures/`) is adapted from the [Bonsai Image Android sample](https://huggingface.co/litert-community/Bonsai-Image-ternary-4B/tree/main/android), copyright 2026 Daisuke Majima. The source files carry an Apache 2.0 notice and the sample's folder carries the MIT license kept in `LICENSE-sample.txt`. Changed here: renamed the package and rewrote the pipeline for this app.
- **Bonsai Image 4B**, copyright 2026 Prism ML, Inc., Apache 2.0. It is built from FLUX.2 [klein] 4B (Black Forest Labs, Apache 2.0) and Qwen3-4B (Alibaba Cloud, Apache 2.0). The app downloads the model; its tokenizer tables are included in `app/src/main/assets/pictures/`. Pictures are created using Bonsai Image by Prism ML.

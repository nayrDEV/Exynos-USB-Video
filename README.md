# Exynos USB Video (`v0.1.0-beta`)

Espelhamento de vídeo **ultra-low latency** via **USB 2.0 (480 Mbps)** criado exclusivamente para smartphones **Samsung Galaxy com SoC Exynos e GPU AMD RDNA Xclipse** (ex.: **Galaxy A55 / Exynos 1480 / Xclipse 530**, **A56 / Exynos 1580 / Xclipse 540**) que não possuem saída de vídeo USB-C (DisplayPort Alt Mode / USB 3.x) nem Samsung DeX nativo.

> **Versão Beta `0.1.0-beta` — Escopo atual:**
> - **Apenas vídeo + controles (mouse, teclado e gamepad)** — **sem áudio** nesta beta (o cabeçalho binário já reserva o pacote `0x03` para áudio futuro).
> - **Requer um receptor ativo** rodando no PC (**Linux AppImage**, **Windows 7+ `.exe`**) ou em um dongle dedicado (**Radxa ZERO 3W**).
> - **Zero Root no Android** — usa apenas **Shizuku (`uid=2000`)**.
> - **Verificação estrita de hardware:** o app valida na inicialização tanto o SoC Samsung Exynos (`Build.SOC_MODEL` / `s5e*`) quanto o renderizador EGL contendo `"Xclipse"`, recusando aparelhos incompatíveis de forma limpa.

---

## Auto-Configuração Automática

O projeto foi desenhado para exigir o mínimo possível de configuração manual:

1. **Handshake USB AOA 2.0 automático:** ao plugar o celular no PC com o receptor aberto, o receptor detecta automaticamente qualquer dispositivo Samsung (`VID 0x04E8`), negocia o protocolo **Android Open Accessory 2.0**, chaveia o celular para `18D1:2D00/2D01` e acorda o app no Android em **0 ms** (`UsbAttachActivity`) sem gastar CPU em segundo plano quando desconectado.
2. **Resolução, taxa de atualização e rotação automáticas:** o daemon Android lê a geometria nativa real do `Display 0` (ex.: `1080x2340 @ 120 Hz` no Galaxy A55) e reconfigura o codificador + receptor automaticamente sempre que você gira o aparelho (retrato ↔ paisagem) ou alterna o modo **16:9 SmartView (`1920x1080`)**.
3. **Detecção automática de aceleração em hardware no receptor:**
   - **Linux:** tenta **VA-API + Zero-Copy EGL DMA-BUF (GLES3)** automaticamente; se o driver/compositor não suportar importação DMA-BUF, cai sozinho para upload NV12 ou decodificação CPU.
   - **Windows 7 SP1 – 11:** tenta **D3D11VA Zero-Copy + `VideoProcessorBlt`** (com flip-discard / tearing no Win10/11); em Windows 7 limpo ou GPUs antigas cai automaticamente para **DXVA2 + Direct3D 9Ex `StretchRect`** e, se a GPU não tiver decodificador HEVC, usa **AVX2/SSE4 multi-thread** na CPU.
4. **Restauração automática de tela:** se o modo **16:9 SmartView (`1920x1080`)** estiver ativo, o serviço restaura automaticamente a resolução nativa (`1080x2340`) e destrava a rotação assim que você para o espelhamento, desconecta o cabo USB ou o processo é encerrado.
5. **Recuperação automática de stream:** qualquer lacuna na sequência de pacotes USB dispara um pedido instantâneo de quadro-chave (`EXD_PKT_CTRL_IDR_REQ`) pelo canal USB Bulk OUT, evitando imagem corrompida.

---

## Como Funciona — O Caminho Completo da Conversão de Vídeo

Em vez de usar `adb forward` + TCP/IP + captura de tela via CPU (que gera atraso, jitter e alto uso de processador), o **Exynos USB Video** move o quadro quase inteiro **dentro do silício dedicado** (GPU → MFC → USB 2.0 → VPU/VA-API/D3D11VA → Tela):

```text
[CELULAR — Samsung Galaxy A55 (Exynos 1480 / Xclipse 530, Sem Root)]
  1. Display 0 (SurfaceFlinger / OLED 1080x2340 @ 120Hz ou 16:9 1920x1080)
       │  (Zero-Copy — nenhuma cópia de pixel na CPU)
       ▼
  2. Shizuku UserService (uid=2000) -> DisplayManager.createVirtualDisplay(mirror Display 0)
       │  (Surface ligada diretamente à entrada do bloco de hardware)
       ▼
  3. Bloco de Silício Exynos MFC (`c2.exynos.hevc.encoder`)
       • HEVC Main / High Tier Level 5.1 (até 120 Mbps VBR, teto QP I<=20 / P<=22)
       • Zero B-Frames (KEY_MAX_B_FRAMES=0, KEY_LATENCY=0, KEY_LOW_LATENCY=1)
       │  (Callback libera o buffer do MediaCodec em < 0.1 ms — nunca trava o celular!)
       ▼
  4. Fila Circular TX Assíncrona (UsbAoaTransport — 6 slots pré-alocados, zero GC)
       • Empacota cabeçalho binário LE de 24 bytes ("EXDX" + seq + timestamp ns)
       • Guarda de pacote curto USB 2.0 (evita travar em múltiplos exatos de 512 bytes)
       ▼
  5. Barramento USB 2.0 High-Speed (480 Mbps) — AOA 2.0 Raw Bulk (sem TCP/IP, sem adbd)
       │
       ▼
[RECEPTOR — C11 Puro (Linux AppImage / Windows 7+ .exe / Radxa ZERO 3W)]
  6. Motor libusb Assíncrono (8 URBs de 64 KiB em voo simultâneo = 512 KiB)
       • Reassembla pacotes "EXDX"; detecta lacuna de seq -> dispara IDR via Bulk OUT
       ▼
  7. Decodificador Dedicado em Hardware (Decode-All / Present-Latest)
       • Linux (ThinkPad AMD Vega 8): FFmpeg VA-API (LOW_DELAY, 1 thread HW)
       • Windows 8/10/11:             FFmpeg D3D11VA (mesmo ID3D11Device da renderização)
       • Windows 7 SP1:               FFmpeg DXVA2 -> fallback CPU AVX2/SSE4 slice-thread
       • Radxa ZERO 3W (RK3566):      Rockchip MPP (rkvdec, immediate_out=1)
       • Todos os P-frames são decodificados em ordem (~1–2 ms) para manter referência
         limpa, mas o slot de exibição tem profundidade 1 (Latest-Frame-Wins): quadros
         atrasados são descartados antes de ir para a tela.
       ▼
  8. Conversão de Cor NV12 (BT.709) -> RGB e Scanout Zero-Copy na GPU
       • Linux:   VA-API -> DRM_PRIME -> EGLImageKHR -> Shader GLES3 (VSync OFF, wakeup 0 ms)
       • Windows: D3D11VA -> ID3D11VideoContext::VideoProcessorBlt (sem precisar de d3dcompiler)
                  ou D3D9Ex StretchRect (Win7 limpo) -> Present imediato (tearing/flip-discard)
       • Radxa:   DMA-BUF NV12 direto no plano DRM/KMS HDMI (sem gerenciador de janelas)

[CANAL DE RETORNO HID HÍBRIDO — Receptor -> Celular]
  • Gamepads (SDL2 / XInput / evdev) ──► AOA 2.0 Kernel HID (EP0 54–57) -> cria controle
    real `uhid` no kernel Android (reconhecido nativamente por emuladores de Switch!)
  • Mouse e Teclado ──► USB Bulk OUT ("EXDX") -> Shizuku `InputManagerGlobal.injectInputEvent`
```

---

## Como o Projeto Foi Construído (Processo de Engenharia)

Este projeto nasceu para resolver uma limitação física de smartphones intermediários Samsung (como o **Galaxy A55**): eles têm GPU AMD RDNA (**Xclipse 530**) e bloco de vídeo **Exynos MFC** capazes de codificar **1080p/2340p a 120 FPS** em HEVC, mas possuem porta USB-C fisicamente limitada a **USB 2.0** (sem pinos SuperSpeed nem DP Alt Mode).

Decisões técnicas e otimizações aplicadas ao longo do desenvolvimento (testadas ao vivo em um **Galaxy A55 SM-A556E rodando Android 17 / One UI 9.0** conectado a um **ThinkPad T14 Gen 2 AMD Ryzen 7 PRO 5850U / Vega 8 no CachyOS**):

1. **Por que USB AOA 2.0 Raw Bulk em vez de ADB/scrcpy sobre TCP?**
   - Elimina o daemon `adbd`, a pilha TCP/IP (Nagle, fragmentação, loopback) e permite que o próprio sistema operacional acorde o app automaticamente ao conectar o cabo, mantendo 0% de consumo em repouso.
   - O teto prático do USB 2.0 (~35–40 MB/s ≈ 280–320 Mbps) comporta com folga vídeo HEVC em **100–120 Mbps**, preservando qualidade praticamente idêntica a HDMI.
2. **Espelhamento Zero-Copy sem Root no Android 14–17:**
   - Via Shizuku `UserService` (`uid=2000`) + `HiddenApiBypass`, chamamos o método estático oculto `DisplayManager.createVirtualDisplay(name, w, h, displayIdToMirror=0, surface)` (com fallback para `SurfaceControl`), conectando o `Display 0` direto na `Surface` do `MediaCodec` sem popup de gravação de tela (`MediaProjection`).
3. **Eliminando travamentos no celular (TX Assíncrono):**
   - Na primeira versão, escrever no `FileOutputStream` do USB acontecia *dentro* do callback do `MediaCodec` antes do `releaseOutputBuffer()`, o que podia travar o `SurfaceFlinger` durante picos do USB 2.0.
   - Separamos o envio em uma **fila circular pré-alocada de 6 slots + thread dedicada `aoa-usb-tx`**; agora o callback libera o buffer do MFC em `< 0.1 ms` e a CPU total do codificador fica em **~0.4%** (100% no silício `samsung.hardware.media.c2@1.2-service`).
4. **Eliminando artefatos de compressão (VBR 120 Mbps + Teto de QP):**
   - `CBR` rígido a 120 FPS somado a `intra-refresh` gerava blocos/faixas em rolagem rápida e movimento intenso.
   - Mudamos o padrão para **VBR até 120 Mbps** em **HEVC Main / High Tier Level 5.1**, removemos o intra-refresh contínuo e aplicamos teto de quantização **`KEY_VIDEO_QP_I_MAX=20` / `KEY_VIDEO_QP_P_MAX=22`** (validado ao vivo no Exynos 1480 MFC), reduzindo também o aquecimento e o tráfego em telas estáticas.
5. **Modo 16:9 estilo Samsung Smart View (`1920x1080`):**
   - Adicionamos um botão no app Android para alternar ao vivo entre **Orientação Nativa (`1080x2340`)** e **16:9 SmartView (`1920x1080` paisagem)** via `IWindowManager.setForcedDisplaySize(0, 1080, 1920)` + trava de rotação em paisagem, removendo barras pretas em monitores/TVs 16:9 e restaurando automaticamente o padrão na desconexão.
6. **Receptores em C11 Puro (Máxima Velocidade):**
   - **Linux:** C11 + `libusb` assíncrono + FFmpeg VA-API + Zero-Copy EGL DMA-BUF + wakeup instantâneo por `SDL_PushEvent()` (sem loop de sleep), empacotado como **AppImage** portátil.
   - **Windows 7 SP1 – Windows 11:** C11 puro cross-compilado com LLVM-MinGW (`-O3 -flto`, `_WIN32_WINNT=0x0601`) linkando **estaticamente** `libusb-1.0` e um FFmpeg mínimo apenas de HEVC (`D3D11VA` + `DXVA2` + `nasm` AVX2/SSE4), gerando um **único `.exe` de 2.2 MB sem nenhuma DLL externa**.

### Latência Esperada (Pipeline Ponta a Ponta)
| Taxa de Atualização | Intervalo VSync | Latência Esperada |
| :--- | :---: | :---: |
| **120 Hz** | 8,33 ms | **~15 – 22 ms** (praticamente imperceptível) |
| **60 Hz** | 16,67 ms | **~25 – 38 ms** |

*(O app inclui ainda um **HUD de Benchmark de Latência** com contador em milissegundos/microssegundos e código de barras binário de 16 bits para medição real câmera-a-câmera em 240 fps.)*

---

## Estrutura do Repositório

```text
Exynos-USB-Video/
├── android-daemon/                     # App Android leve em Kotlin + Shizuku (uid=2000)
│   └── app/src/main/
│       ├── AndroidManifest.xml         # Filtro USB_ACCESSORY_ATTACHED + ShizukuProvider
│       ├── aidl/.../IPrivilegedDisplayService.aidl
│       └── java/com/nayrdev/exynosdisplay/
│           ├── ExynosXclipseValidator.kt     # Gate estrito de SoC Exynos + GPU Xclipse
│           ├── PrivilegedDisplayService.kt   # Mirror Display 0, 16:9 SmartView, InputManagerGlobal
│           ├── HevcLowLatencyEncoder.kt      # c2.exynos.hevc.encoder (VBR 120M, QP<=22, 0 B-frames)
│           ├── UsbAoaTransport.kt            # TX assíncrono em fila circular + guarda 512B + RX HID
│           ├── MirrorForegroundService.kt    # Orquestração, rotação dinâmica e restore seguro
│           ├── ShizukuBridge.kt              # Binder IPC com espera sticky anti-race
│           ├── BenchmarkOverlay.kt           # HUD de alta precisão para teste de latência em 240fps
│           ├── UsbAttachActivity.kt          # Gatilho transparente de 0ms ao conectar USB
│           ├── MainActivity.kt               # Painel de status, bitrate, VBR/CBR e toggle 16:9
│           └── SelfTest.kt                   # Autoteste via ADB app_process
├── linux-receiver/                     # Receptor unificado em C11 (ThinkPad Beta & Radxa Prod)
│   ├── CMakeLists.txt                  # -DTARGET_DESKTOP=ON (VA-API) / -DTARGET_RADXA=ON (RKMPP)
│   ├── include/protocol.h              # Protocolo binário "EXDX" (24 bytes LE)
│   ├── udev/99-exynos-custom-dex.rules # Permissões USB sem root no Linux
│   ├── scripts/
│   │   ├── build_appimage.sh           # Empacotador do AppImage x86_64
│   │   └── edid_probe.sh               # Leitura de EDID HDMI no Radxa
│   └── src/
│       ├── main.c, aoa_handshake.c, usb_stream.c
│       ├── decoder_vaapi.c             # ThinkPad/Linux: VA-API + EGL DMA-BUF + GLES3
│       ├── decoder_rkmpp.c             # Radxa ZERO 3W: Rockchip MPP + DRM/KMS direto
│       └── input_forwarder.c           # Mouse/Teclado Bulk OUT + Gamepad AOA Kernel HID
└── windows-receiver/                   # Receptor standalone em C11 para Windows 7 SP1 – Windows 11
    ├── build_windows.sh                # Cross-compile estático (-O3 -flto, 2.2 MB, 0 DLLs)
    ├── res/app.manifest & app.rc       # Manifesto Win7–Win11 + ícone embutido
    └── src/
        ├── main_win.c, aoa_win.c, usb_stream_win.c
        ├── decoder_win.c               # D3D11VA Zero-Copy VideoProcessorBlt + D3D9Ex/DXVA2 Win7
        └── input_win.c                 # Win32 Mouse/KB + XInput (Win7+) -> AOA Kernel HID
```

---

## Tutorial de Setup Passo a Passo (Do Zero até o Primeiro Espelhamento)

> **Pré-requisitos:**
> - Smartphone Samsung Galaxy com **Exynos + GPU Xclipse** (ex.: Galaxy A55, A56, S22/S24 Exynos).
> - Cabo USB-C de dados (mesmo USB 2.0 comum — cabos só de carregamento não funcionam).
> - Um PC com **Linux** ou **Windows 7 SP1+** (ou Radxa ZERO 3W) rodando o receptor.

### Parte 1 — Preparando o Celular (Uma Única Vez)

1. **Baixe os arquivos da Release `v0.1.0-beta`** na aba **[Releases](https://github.com/nayrDEV/Exynos-USB-Video/releases)** (`ExynosXclipseDisplay-Android.apk` + o receptor do seu PC).
2. **Ative as Opções do Desenvolvedor no Samsung:**
   - Vá em **Configurações → Sobre o telefone → Informações do software** e toque **7 vezes** em **Número de compilação**.
3. **Instale e inicie o Shizuku (sem root):**
   - Instale o app **[Shizuku](https://shizuku.rikka.app/)** (Play Store ou GitHub).
   - Conecte o celular a uma rede Wi-Fi, vá em **Configurações → Opções do desenvolvedor → Depuração sem fio** e ative-a.
   - Abra o **Shizuku** → toque em **Pareamento** → em **Depuração sem fio**, toque em **Parear dispositivo com código** e digite o código na notificação do Shizuku.
   - Volte ao Shizuku e toque em **Iniciar**. *(Usar Depuração sem fio garante que o Shizuku continue rodando mesmo quando você desplugar/plugar o cabo USB.)*
4. **Instale e autorize o `Exynos USB Video`:**
   - Instale o arquivo `ExynosXclipseDisplay-Android.apk`.
   - Abra o app **Exynos Xclipse Display**:
     - Confirme que o card **HARDWARE GATE** mostra verde **`PASS`** (ex.: `Verified Samsung Exynos 1480 (Xclipse 530)`).
     - Toque em **1. Grant Shizuku Permission (uid=2000)** → **Permitir sempre**.
     - *(Opcional)* Toque em **2. Grant Overlay Permission** caso queira usar o HUD de teste de latência (240 fps).
   - Escolha suas preferências no app (podem ser trocadas ao vivo durante o uso):
     - **Display Mode:** `Native Orientation` (resolução nativa do celular) ou **`16:9 SmartView (1920x1080 Landscape)`** (preenche monitores/TVs 16:9 sem tarjas pretas).
     - **HEVC Bitrate:** `100 Mbps` ou `120 Mbps` (recomendado).
     - **Rate Control:** `VBR + QP Clamp` (padrão — imagem mais nítida e menor aquecimento).

---

### Parte 2A — Configurando o Receptor no Linux (AppImage)

1. **Instale a regra USB `udev` (uma única vez, para não precisar de `sudo`):**
   ```bash
   sudo cp linux-receiver/udev/99-exynos-custom-dex.rules /etc/udev/rules.d/
   sudo udevadm control --reload-rules && sudo udevadm trigger
   ```
2. **Dê permissão de execução e abra o AppImage:**
   ```bash
   chmod +x ExynosXclipseReceiver-Linux-x86_64.AppImage
   ./ExynosXclipseReceiver-Linux-x86_64.AppImage
   ```
   *(Você também pode apenas dar duplo clique no `.AppImage` pelo gerenciador de arquivos.)*
3. **Conecte o cabo USB-C do celular no PC:**
   - O receptor detecta o Samsung automaticamente, faz o handshake AOA 2.0 e a janela muda para **`USB AOA Connected`**.
   - Na primeira conexão, o Android mostra o aviso *"Permitir que Exynos Xclipse Display acesse o acessório USB?"* → marque **Sempre abrir** e toque em **OK**.
   - O espelhamento em até **120 Hz** aparece imediatamente na tela!

---

### Parte 2B — Configurando o Receptor no Windows 7 SP1 / 8 / 10 / 11 (`.exe` Standalone)

1. **Baixe `ExynosXclipseReceiver-Windows-x64.exe`** (executável único de **2,2 MB**, não precisa instalar nada nem extrair DLLs).
   - *Apenas no Windows 7 SP1 limpo:* certifique-se de que o update **Universal CRT (KB2999226)** do Windows Update esteja instalado.
2. **Driver WinUSB (uma única vez no Windows):**
   - Conecte o celular no PC e abra o `ExynosXclipseReceiver-Windows-x64.exe`.
   - Se a barra de título avisar para vincular o driver **WinUSB** (porque o Windows atribuiu o driver MTP padrão da Samsung):
     1. Baixe e abra o **[Zadig](https://zadig.akeo.ie/)**.
     2. No menu superior, ative **Options → List All Devices**.
     3. Selecione seu aparelho Samsung (ou **Android Accessory Interface** `18D1:2D00` / `18D1:2D01`), escolha **WinUSB** na caixa à direita e clique em **Replace Driver / Install Driver**.
     4. Reconecte o cabo USB.
3. **Abra o `ExynosXclipseReceiver-Windows-x64.exe`** (duplo clique) e aceite o aviso de acessório USB no celular (marque **Sempre abrir** → **OK**).
   - *Flags opcionais por terminal:* `--d3d9` (forçar Direct3D 9Ex em GPUs muito antigas), `--sw-decode` (forçar decodificação CPU AVX2/SSE4), `-f` (iniciar em tela cheia), `-v` (log detalhado), `--help`.

---

### Parte 3 — Atalhos e Solução Rápida de Problemas

| Atalho (Linux e Windows) | Ação |
| :--- | :--- |
| `F11` ou `Ctrl Direito + F` | Alternar tela cheia |
| `Ctrl Direito + B` | Ligar/desligar HUD de benchmark de latência (240 fps) no celular |
| `Ctrl Direito + R` | Forçar quadro-chave HEVC (IDR) imediato |
| `Ctrl Direito + T` | Alternar clique do mouse entre ponteiro Mouse e Toque (Touchscreen) |
| `Ctrl Direito + Q` | Desconectar e sair |

- **Janela fica em `"USB AOA Connected! Waiting for Galaxy A55 stream..."`:** verifique se o **Shizuku** está com status **Executando** no celular (se você iniciou o Shizuku via ADB USB em vez de Depuração sem fio, desconectar o cabo encerra o Shizuku) e se você tocou em **OK** na permissão de acessório USB.
- **Gamepad / Emulador de Switch:** conecte qualquer controle Xbox/XInput (Windows) ou controle SDL2/USB/BT (Linux) no PC — ele é registrado automaticamente via **AOA 2.0 Kernel HID** como controle nativo no Android.

---

## Compilando a Partir do Código-Fonte

- **Linux (Desktop VA-API / AppImage):**
  ```bash
  cmake -S linux-receiver -B linux-receiver/build -G Ninja -DTARGET_DESKTOP=ON
  cmake --build linux-receiver/build
  ./linux-receiver/scripts/build_appimage.sh
  ```
- **Radxa ZERO 3W (RK3566 RKMPP + DRM/KMS):**
  ```bash
  cmake -S linux-receiver -B linux-receiver/build-radxa -G Ninja -DTARGET_RADXA=ON
  cmake --build linux-receiver/build-radxa
  ```
- **Windows 7+ x64 (Cross-compile via LLVM-MinGW):**
  ```bash
  ./windows-receiver/build_windows.sh
  ```
- **Android APK:**
  ```bash
  cd android-daemon && ./gradlew assembleRelease
  ```

---

## Licença
Distribuído sob a licença **Apache 2.0** ([LICENSE](LICENSE)).

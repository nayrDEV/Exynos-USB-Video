# Exynos USB Video (`v0.4.1`)

Espelhamento de vídeo **ultra-low latency** + **Modo Desktop AOSP / Samsung completo (`1920×1080`, todas as janelas em Desktop Mode)** + **áudio Studio Lossless** via **USB 2.0 (480 Mbps)** criado exclusivamente para smartphones **Samsung Galaxy com SoC Exynos e GPU AMD RDNA Xclipse** (ex.: **Galaxy A55 / Exynos 1480 / Xclipse 530**, **A56 / Exynos 1580 / Xclipse 540**) que não possuem saída de vídeo USB-C (DisplayPort Alt Mode / USB 3.x) nem Samsung DeX nativo.

> **Novidades da versão `v0.4.1` (ver [CHANGELOG.md](CHANGELOG.md)):**
> - **Modo Desktop completo em TODAS as janelas (incluindo múltiplas abas no Samsung Internet):** display secundário configurado como `Display.TYPE_EXTERNAL` (`,external`) + `dex_on_external_display=1` + `DefaultTaskDisplayArea` em `FREEFORM (5)` + `wm set-multi-window-config --supportsNonResizable 1 --respectsActivityMinWidthHeight -1` (tudo 100% restaurado ao parar). Libera `TabBarLayout` de múltiplas abas no **Samsung Internet (`SBrowser`)**, layouts desktop de navegadores/apps e janelas redimensionáveis até em apps não-redimensionáveis. *(Nota One UI 9: `TYPE_EXTERNAL` ativa o limite de 60 Hz do `DisplayModeDirector` da Samsung; para 120 Hz em emuladores, use `16:9 Full` + `⚡ Modo Performance`.)*
>
> **Destaques mantidos da `v0.4.0`:**
> - **Latência de Host no Linux derrubada de `5,10 ms` para `0,44 ms` (`swap 0,12 ms` — 34× mais rápido!):** cache persistente de `VASurfaceID → EGLImageKHR` DMA-BUF, protocolo Wayland **`wp_tearing_control_v1` (ASYNC)** nativo para KWin/Sway/Hyprland e eliminação de `glClear()` redundante em tela cheia.
> - **Windows 7 SP1–11 Ultra-Low-Latency (`D3D11 → D3D9Ex → GDI`):** `SetMaximumFrameLatency(1)` em D3D11/D3D9Ex, `IDXGISwapChain2` waitable em Win10/11, cache de `ID3D11VideoProcessorInputView` e telemetria `Host (dec / swap | USB RTT)` na barra de título.
> - **Transporte USB AOA 2.0 Direct-Syscall (`DirectByteBuffer` + `Os.write`) + Pool Zero-Alloc no PC:** elimina o fatiamento de `8 KiB` e cópias JNI do `FileOutputStream` no Android, alinha ao `BULK_BUFFER_SIZE = 16 KiB` do kernel, adiciona ring pool `AVBufferRef` zero-alloc, detector `exd_hevc_has_vps()`, fast-path single-URB `12 × 32 KiB` e tuning hardware Exynos MFC (`disable-dfr=1`, `ref-pframes=1`, `weighted-prediction=0`).
> - **Alívio real para Emuladores + Fim do overhead de Mouse/Touch via PC:** removido encaminhamento de mouse/touch pelo PC (0 polling, 0 Binder IPC no Android; mouses/controles Bluetooth/USB conectados ao celular seguem com roteamento nativo), áudio USB com **silence-skip (`0` pacotes no silêncio)** e troca automática para **`16-bit LPCM` (`1,54 Mbps`)** no **`⚡ Modo Performance`** (mantendo **`1080p HEVC 120 Mbps`** e **`32-bit Float`** no modo normal).

---

## Auto-Configuração Automática

O projeto foi desenhado para exigir o mínimo possível de configuração manual:

1. **Handshake USB AOA 2.0 automático + Diagnóstico WinUSB no Windows:** ao plugar o celular no PC com o receptor aberto, o receptor detecta automaticamente qualquer dispositivo Samsung (`VID 0x04E8`), negocia o protocolo **Android Open Accessory 2.0**, chaveia o celular para `18D1:2D00/2D01` e acorda o app no Android em **0 ms** (`UsbAttachActivity`). No Windows, se faltar o driver **WinUSB**, a própria janela mostra o `VID:PID`, o driver conflitante e o passo a passo guiado do **Zadig**.
2. **Resolução, taxa de atualização e rotação automáticas:** o daemon Android lê a geometria nativa real do `Display 0` (ex.: `1080x2340 @ 120 Hz` no Galaxy A55) e reconfigura o codificador + receptor automaticamente sempre que você gira o aparelho (retrato ↔ paisagem) ou alterna o modo **16:9 SmartView (`1920x1080`)**.
3. **Detecção automática de aceleração em hardware no receptor:**
   - **Linux:** tenta **VA-API + Zero-Copy EGL DMA-BUF (GLES3)** automaticamente; se o driver/compositor não suportar importação DMA-BUF, cai sozinho para upload NV12 ou decodificação CPU.
   - **Windows 7 SP1 – 11:** tenta **D3D11VA Zero-Copy + `VideoProcessorBlt`** (com flip-discard / tearing no Win10/11); se a GPU não tiver HEVC em hardware (ex.: Radeon HD 5450) ou for Windows 7 limpo, muda automaticamente para **CPU SIMD multi-core** (SSE4.2 / AVX1 / AVX2) + fallback em tempo real **`D3D11 → D3D9Ex → GDI StretchDIBits`**.
4. **Restauração automática de tela, áudio e energia:** ao parar o espelhamento ou desconectar o cabo USB, o serviço restaura automaticamente a resolução nativa, a rotação, o roteamento de áudio do sistema (`AUTO`) e o tempo de tela original.
5. **Recuperação automática de stream:** qualquer lacuna na sequência de pacotes USB dispara um pedido instantâneo de quadro-chave (`EXD_PKT_CTRL_IDR_REQ`) pelo canal USB Bulk OUT e reenvia a configuração de áudio.

---

## Como Funciona — O Caminho Completo de Vídeo + Áudio

Em vez de usar `adb forward` + TCP/IP + captura de tela via CPU (que gera atraso, jitter e alto uso de processador), o **Exynos USB Video** move o vídeo quase inteiro **dentro do silício dedicado** e multiplexa **LPCM Lossless puro** no mesmo túnel USB 2.0:

```text
[CELULAR — Samsung Galaxy A55 (Exynos 1480 / Xclipse 530, Sem Root)]
  1. Vídeo (Display 0 -> Exynos MFC HEVC Zero-Copy)
       • Shizuku UserService (uid=2000) -> DisplayManager.createVirtualDisplay(mirror Display 0)
       • c2.exynos.hevc.encoder: HEVC Main / High Tier 5.1 (até 120 Mbps VBR, QP I<=20 / P<=22)
       • Zero B-Frames (KEY_MAX_B_FRAMES=0, KEY_LATENCY=0, KEY_LOW_LATENCY=1)
       ▼
  2. Áudio Studio Lossless (REMOTE_SUBMIX via uid=2000, opcional ao vivo: USB PC / Celular / BT)
       • 48 kHz Estéreo 32-bit IEEE Float LPCM sem compressão (3,07 Mbps, 0,0 ms de codec)
       • Blocos de 5 ms (240 frames) -> Pipe IPC -> fila TX dedicada sem GC
       ▼
  3. Fila Circular TX Assíncrona (UsbAoaTransport — 6 slots vídeo + 16 slots áudio, zero GC)
       • Cabeçalho binário LE de 24 bytes ("EXDX" + tipo + seq + timestamp ns)
       • Guarda de pacote curto USB 2.0 (evita travar em múltiplos exatos de 512 bytes)
       ▼
  4. Barramento USB 2.0 High-Speed (480 Mbps) — AOA 2.0 Raw Bulk (sem TCP/IP, sem adbd)
       ▼
[RECEPTOR — C11 Puro no PC (Linux AppImage / Windows 7+ .exe)]
  5. Motor libusb Assíncrono (8 URBs de 64 KiB em voo simultâneo = 512 KiB)
       • Demultiplexa vídeo (0x01/0x02) e áudio LPCM (0x05/0x03); pede IDR em lacunas de seq
       ▼
  6. Vídeo (Decode-All / Present-Latest — profundidade 1)
       • Linux:   FFmpeg VA-API -> DRM_PRIME -> EGLImageKHR -> GLES3 (VSync OFF, wakeup 0 ms)
       • Windows: D3D11VA Zero-Copy -> fallback automático CPU multi-core + D3D9Ex / GDI
       ▼
  7. Áudio Lossless (Sincronizado, teto de latência <= 40 ms)
       • Linux:   SDL2 Audio (AUDIO_F32LSB / AUDIO_S16LSB direto no PipeWire/PulseAudio)
       • Windows: WinMM waveOut (WAVE_FORMAT_EXTENSIBLE 32-bit Float -> fallback 16-bit PCM)

[CANAL DE RETORNO HID HÍBRIDO — Receptor -> Celular]
  • Gamepads (SDL2 / XInput) ──► AOA 2.0 Kernel HID (EP0 54–57) -> controle nativo `uhid`
  • Mouse e Teclado ──► USB Bulk OUT ("EXDX") -> Shizuku `InputManagerGlobal.injectInputEvent`
```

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
├── CHANGELOG.md                        # Histórico de versões (v0.1.0-beta -> v0.2.0)
├── android-daemon/                     # App Android leve em Kotlin + Shizuku (uid=2000)
│   └── app/src/main/
│       ├── AndroidManifest.xml         # Filtro USB_ACCESSORY_ATTACHED + WAKE_LOCK + ShizukuProvider
│       ├── aidl/.../IPrivilegedDisplayService.aidl
│       └── java/com/nayrdev/exynosdisplay/
│           ├── ExynosXclipseValidator.kt     # Gate estrito de SoC Exynos + GPU Xclipse
│           ├── PrivilegedDisplayService.kt   # Mirror Display 0, 16:9, Keep Awake, Audio Capture & Routing, HID
│           ├── HevcLowLatencyEncoder.kt      # c2.exynos.hevc.encoder (VBR 120M, QP<=22, 0 B-frames)
│           ├── UsbAoaTransport.kt            # TX assíncrono vídeo + áudio sem GC + guarda 512B + RX HID
│           ├── MirrorForegroundService.kt    # Orquestração, seletor de áudio ao vivo, notificação e restore
│           ├── ShizukuBridge.kt              # Binder IPC com espera sticky anti-race
│           ├── BenchmarkOverlay.kt           # HUD de alta precisão para teste de latência em 240fps
│           ├── UsbAttachActivity.kt          # Gatilho transparente de 0ms ao conectar USB
│           ├── MainActivity.kt               # Painel de status, saída de áudio (USB/Celular/BT), bitrate e 16:9
│           └── SelfTest.kt                   # Autoteste ao vivo via ADB app_process (vídeo + áudio + rotas)
├── linux-receiver/                     # Receptor em C11 para Linux Desktop (VA-API + EGL DMA-BUF + SDL2)
│   ├── CMakeLists.txt                  # Build otimizado -O3 (-DTARGET_DESKTOP=ON)
│   ├── include/protocol.h              # Protocolo binário "EXDX" (vídeo HEVC + áudio LPCM + HID)
│   ├── udev/99-exynos-custom-dex.rules # Permissões USB sem root no Linux
│   ├── scripts/build_appimage.sh       # Empacotador do AppImage x86_64
│   └── src/
│       ├── main.c, aoa_handshake.c, usb_stream.c
│       ├── decoder_vaapi.c             # Linux: VA-API + EGL DMA-BUF + GLES3
│       ├── audio_linux.c               # Linux: SDL2 Audio 32-bit Float / 16-bit LPCM anti-drift
│       └── input_forwarder.c           # Mouse/Teclado Bulk OUT + Gamepad AOA Kernel HID
└── windows-receiver/                   # Receptor standalone em C11 para Windows 7 SP1 – Windows 11
    ├── build_windows.sh                # Cross-compile estático (-O3 -flto, 2.2 MB, 0 DLLs)
    ├── res/app.manifest & app.rc       # Manifesto Win7–Win11 + ícone embutido
    └── src/
        ├── main_win.c                  # Painel visual de status + assistente WinUSB/Zadig
        ├── aoa_win.c                   # Handshake AOA + diagnóstico USB via Windows SetupAPI
        ├── usb_stream_win.c            # Motor libusb assíncrono
        ├── decoder_win.c               # D3D11VA -> CPU multi-core -> fallback automático D3D9Ex / GDI
        ├── audio_win.c                 # WinMM waveOut 32-bit Float / 16-bit LPCM (Win7+)
        └── input_win.c                 # Win32 Mouse/KB + XInput (Win7+) -> AOA Kernel HID
```

---

## Tutorial de Setup Passo a Passo (Do Zero até o Primeiro Espelhamento)

> **Pré-requisitos:**
> - Smartphone Samsung Galaxy com **Exynos + GPU Xclipse** (ex.: Galaxy A55, A56, S22/S24 Exynos).
> - Cabo USB-C de dados (mesmo USB 2.0 comum — cabos só de carregamento não funcionam).
> - Atualmente precisa de um **PC com Linux ou Windows 7 SP1+** rodando o receptor.

### Parte 1 — Preparando o Celular (Uma Única Vez)

1. **Baixe os arquivos da Release `v0.2.0`** na aba **[Releases](https://github.com/nayrDEV/Exynos-USB-Video/releases)** (`ExynosXclipseDisplay-Android.apk` + o receptor do seu PC).
2. **Ative as Opções do Desenvolvedor no Samsung:**
   - Vá em **Configurações → Sobre o telefone → Informações do software** e toque **7 vezes** em **Número de compilação**.
3. **Instale e inicie o Shizuku (sem root):**
   - Instale o app **[Shizuku](https://shizuku.rikka.app/)** (Play Store ou GitHub).
   - Conecte o celular a uma rede Wi-Fi, vá em **Configurações → Opções do desenvolvedor → Depuração sem fio** e ative-a.
   - Abra o **Shizuku** → toque em **Pareamento** → em **Depuração sem fio**, toque em **Parear dispositivo com código** e digite o código na notificação do Shizuku.
   - Volte ao Shizuku e toque em **Iniciar**. *(Usar Depuração sem fio garante que o Shizuku continue rodando mesmo quando você desplugar/plugar o cabo USB.)*
4. **Instale e autorize o `Exynos USB Video`:**
   - Instale o arquivo `ExynosXclipseDisplay-Android.apk`.
   - Abra o app **Exynos USB Video**:
     - Confirme que o card **HARDWARE GATE** mostra verde **`PASS`** (ex.: `Verified Samsung Exynos 1480 (Xclipse 530)`).
     - Toque em **1. Grant Shizuku Permission (uid=2000)** → **Permitir sempre**.
     - *(Opcional)* Toque em **2. Grant Overlay Permission** caso queira usar o HUD de teste de latência (240 fps).
   - Configure no app (tudo pode ser alterado **ao vivo** durante o uso):
     - **Audio Output:** escolha entre **`USB (PC)`** (48 kHz Lossless no PC), **`Celular`** (alto-falante do telefone) ou **`Bluetooth`** (fone/caixa conectada) — também alternável direto pela notificação!
     - **Display Mode:** `Native Orientation (1080x2340)` ou `16:9 SmartView (1920x1080)`.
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
3. **Conecte o cabo USB-C do celular no PC:**
   - Na primeira conexão, o Android mostra o aviso *"Permitir que Exynos USB Video acesse o acessório USB?"* → marque **Sempre abrir** e toque em **OK**.
   - Vídeo (até **120 Hz**) + áudio **48 kHz Lossless** iniciam automaticamente!

---

### Parte 2B — Configurando o Receptor no Windows 7 SP1 / 8 / 10 / 11 (`.exe` Standalone)

1. **Baixe e abra `ExynosXclipseReceiver-Windows-x64.exe`** (executável único de **2,2 MB**, zero DLLs externas).
   - *Apenas no Windows 7 SP1 limpo:* certifique-se de ter o update **Universal CRT (KB2999226)** do Windows Update.
2. **Checagem automática de driver WinUSB / Zadig:**
   - Plugue o celular com o receptor aberto.
   - Se o Windows estiver usando o driver MTP da Samsung ou não tiver driver na interface Android Accessory (`18D1:2D00` / `2D01`), o próprio programa **avisa na tela qual `VID:PID` e driver estão errados** e oferece abrir o **[Zadig](https://zadig.akeo.ie/)** (ou pressione **`Z`** na janela):
     1. No Zadig: **Options → List All Devices**.
     2. Selecione o dispositivo indicado pela janela do receptor (`04E8:...` e, se o celular chavear para AOA sem driver, também `Android Accessory Interface` `18D1:2D00` / `2D01`).
     3. Escolha **WinUSB** à direita e clique em **Replace Driver / Install Driver**.
   - Assim que o WinUSB terminar, o receptor conecta sozinho e exibe vídeo + áudio!
   - *Flags opcionais por terminal:* `--d3d9` (forçar D3D9Ex), `--sw-decode` (forçar CPU multi-core), `--no-driver-popup` (desativar popup do Zadig), `-f` (tela cheia), `-v` (log detalhado), `--help`.

---

### Parte 3 — Atalhos e Solução Rápida de Problemas

| Atalho (Linux e Windows) | Ação |
| :--- | :--- |
| `F11` ou `Ctrl Direito + F` | Alternar tela cheia |
| `Ctrl Direito + B` | Ligar/desligar HUD de benchmark de latência (240 fps) no celular |
| `Ctrl Direito + R` | Forçar quadro-chave HEVC (IDR) imediato |
| `Ctrl Direito + T` | Alternar clique do mouse entre ponteiro Mouse e Toque (Touchscreen) |
| `Ctrl Direito + Q` | Desconectar e sair |
| `Z` / `D` *(Windows, desconectado)* | Abrir download do Zadig (`zadig.akeo.ie`) / Gerenciador de Dispositivos |

- **Janela fica em `"USB AOA Conectado! Aguardando stream..."`:** verifique se o **Shizuku** está rodando no celular (preferencialmente via Depuração sem fio) e se você tocou em **OK** na permissão de acessório USB.
- **Gamepad / Emulador de Switch:** conecte qualquer controle Xbox/XInput (Windows) ou controle SDL2/USB/BT (Linux) no PC — ele é registrado automaticamente via **AOA 2.0 Kernel HID** como controle nativo no Android.

---

## Compilando a Partir do Código-Fonte

- **Linux (Desktop VA-API / AppImage):**
  ```bash
  cmake -S linux-receiver -B linux-receiver/build -G Ninja -DTARGET_DESKTOP=ON
  cmake --build linux-receiver/build
  ./linux-receiver/scripts/build_appimage.sh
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

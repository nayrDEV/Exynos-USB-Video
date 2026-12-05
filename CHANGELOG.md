# Changelog — Exynos USB Video

Todas as mudanças notáveis deste projeto são documentadas neste arquivo.

## [v0.2.0] — 2026-12-05

### Adicionado
- **Áudio Studio Lossless via USB 2.0 (0,0 ms de latência de codec, sem root):**
  - Captura de áudio do sistema via **Shizuku (`uid=2000`) `REMOTE_SUBMIX`** em **48 kHz Estéreo 32-bit IEEE Float LPCM sem compressão (3,07 Mbps)**, com fallback automático para **16-bit LPCM (1,54 Mbps)** e envio em blocos de 5 ms no protocolo binário `EXDX` (`EXD_PKT_AUDIO_CONFIG = 0x05`, `EXD_PKT_AUDIO_FRAME = 0x03`).
  - **Receptor Linux (C11):** novo módulo `linux-receiver/src/audio_linux.c` via **SDL2 Audio** (`AUDIO_F32LSB` / `AUDIO_S16LSB` direto no PipeWire/PulseAudio) com ring buffer anti-drift (teto de 40 ms para manter sincronismo travado nos 120 Hz).
  - **Receptor Windows 7 SP1–11 (C11):** novo módulo `windows-receiver/src/audio_win.c` via **WinMM (`waveOut`)** com suporte nativo a `WAVE_FORMAT_EXTENSIBLE` 32-bit IEEE Float e fallback automático para 16-bit PCM em drivers antigos de Windows 7, mantendo o executável 100% standalone (2,2 MB, zero DLLs externas).
- **Seletor de Saída de Áudio no App Android (`USB (PC)` / `Celular` / `Bluetooth`):**
  - Alternância **ao vivo sem interromper ou piscar o vídeo** entre **Cabo USB (PC Lossless)**, **Alto-falante do celular** (`BUILTIN_SPEAKER`) e **Bluetooth** (`A2DP` / `LE Audio` mostrando o nome do dispositivo conectado), usando `AudioManager.setPreferredDeviceForStrategy` / `cmd audio` via Shizuku (`uid=2000`).
  - Ação rápida diretamente na notificação persistente do espelhamento e restauração automática para o roteamento padrão (`AUTO`) ao desconectar.
- **Tela sempre acesa durante o espelhamento (Keep Screen Awake):**
  - Mantém o smartphone acordado automaticamente (`stay_on_while_plugged_in=7` + `SCREEN_BRIGHT_WAKE_LOCK`) enquanto espelha, restaurando a configuração original do sistema ao parar ou desconectar o cabo.
- **Diagnóstico automático de driver WinUSB / Zadig no Windows (`setupapi.dll`):**
  - Inspeciona em tempo real a árvore USB do Windows para detectar aparelhos Samsung (`VID 04E8`) e interfaces Android Accessory (`18D1:2D00` / `2D01`) sem driver `WinUSB` / `libusbK`.
  - Painel visual integrado na própria janela (fim das telas pretas misteriosas!) mostrando `VID:PID`, driver atual do Windows, passo a passo do Zadig, alerta guiado único e atalhos **`[Z]`** (abrir download oficial do Zadig) e **`[D]`** (abrir Gerenciador de Dispositivos).

### Corrigido & Otimizado (Windows — PCs e GPUs Antigas)
- **Correção de tela preta em GPUs DX11 antigas sem HEVC em hardware (ex.: AMD Radeon HD 5450 / Dell OptiPlex 390 com Core i5-2400):**
  - Corrigido o upload de quadros software no D3D11 (trocado `D3D11_USAGE_DYNAMIC + NV12 + BIND_DECODER` inválido por `D3D11_USAGE_DEFAULT + UpdateSubresource` com fallback automático para `BGRA`).
  - Adicionado **fallback automático em tempo real** `D3D11 → D3D9Ex → Win32 GDI (StretchDIBits)` caso um driver legado falhe ao apresentar quadros.
  - Corrigido gargalo de 1 núcleo quando a GPU não suporta HEVC em hardware: o decodificador detecta a rejeição do hardware e reabre automaticamente em **CPU SIMD multi-thread** (`FF_THREAD_FRAME | FF_THREAD_SLICE`, SSE4.2/AVX1/AVX2, até 4 threads no i5-2400).
- **Correção no handshake AOA no Windows:** erros `LIBUSB_ERROR_NOT_SUPPORTED` / `LIBUSB_ERROR_ACCESS` em aparelhos já em modo AOA (`18D1:2D00/2D01`) sem WinUSB não são mais sobrescritos por `NO_DEVICE` ou `TIMEOUT`.

### Alterado / Pausado
- **Modo Desktop Custom pausado temporariamente:** removidas as opções experimentais de escala/desktop custom da interface Android por instabilidades no launcher nativo da One UI; mantidos os modos estáveis **Native Orientation (`1080×2340`)** e **16:9 SmartView (`1920×1080`)**.

---

## [v0.1.0-beta] — 2026-12-03

### Adicionado
- Lançamento inicial do **Exynos USB Video** para smartphones Samsung Galaxy com SoC Exynos + GPU AMD RDNA Xclipse (testado em Galaxy A55 / Exynos 1480 / Xclipse 530).
- Espelhamento **zero-copy** via Shizuku (`uid=2000`) + codificação hardware **Exynos MFC HEVC** (VBR até 120 Mbps, teto QP `I<=20 / P<=22`, 0 B-frames) + fila TX assíncrona em USB 2.0 AOA 2.0 Raw Bulk.
- Receptores em **C11 puro**: **Linux AppImage** (FFmpeg VA-API + Zero-Copy EGL DMA-BUF + SDL2) e **Windows 7 SP1–11 `.exe`** standalone de 2,2 MB (D3D11VA + D3D9Ex/DXVA2 + XInput).
- Canal de retorno híbrido: **Gamepads nativos via AOA 2.0 Kernel HID (`uhid`)** + **Mouse/Teclado via Shizuku `InputManagerGlobal`**.
- Modo **16:9 SmartView (`1920×1080`)** com restauração automática e **HUD de benchmark de latência (240 fps)**.

# CLAUDE.md — Exynos USB Video (`dex2.0`)

Guia técnico completo, mapa de arquitetura, comandos de build/teste e regras invioláveis para qualquer agente de IA (Claude Code, OpenCode, Antigravity, etc.) ou desenvolvedor trabalhando neste repositório.

---

## 1. Visão Geral do Projeto

**Exynos USB Video** é uma suíte **zero-root**, de latência ultrabaixa sobre **USB 2.0 AOA 2.0 (Android Open Accessory)** para espelhamento de tela, **Modo Desktop AOSP do Google**, áudio **Studio Lossless LPCM** e controle mouse/teclado/gamepad, feita exclusivamente para smartphones **Samsung Galaxy com SoC Exynos + GPU AMD RDNA Xclipse**.

- **Dispositivo de referência:** Samsung Galaxy A55 (`SM-A556E`, Exynos 1480 / Xclipse 530, Android 17 / API 37 / One UI 9.0).
- **Zero-Root:** Privilégios `uid=2000 (shell)` obtidos via **Shizuku UserService** (`PrivilegedDisplayService`), sem necessidade de desbloquear bootloader ou root.
- **Qualidade máxima (`v0.4.1`):** Vídeo **HEVC (H.265) 120 Mbps VBR (padrão)** com hardware MFC (`c2.exynos.hevc.encoder`), `QP Clamp` (`I<=20 / P<=22`), `High Tier 5.1`, `0 B-frames`, Exynos vendor tuning (`disable-dfr=1`, `ref-pframes=1`, `weighted-prediction=0`; **NUNCA** usar `llwfd-mode=1` pois trava entrada `Surface` em 0 frames!), até **120 FPS reais** (em `Nativo` / `16:9 Full`) + áudio **48 kHz LPCM** (`32-bit Float` 3,07 Mbps normal / `16-bit` 1,54 Mbps no Modo Performance + silence-skip zero-packet).
- **Transporte USB AOA 2.0 (Caminho A):** `UsbAoaTransport.kt` usa pool off-heap `DirectByteBuffer` + `android.system.Os.write()` direto no `f_accessory` (sem fatiamento de 8 KiB do `FileOutputStream`), e os receptores PC usam `12 × 32 KiB` Bulk IN + fast-path single-URB zero-copy + pool pré-alocado de Bulk OUT + pool zero-alloc `AVBufferRef`. *(Caminho B — USB NCM `280–335 Mbps` — documentado em `acoes/roadmap-transporte-ncm.md`.)*
- **Receptores PC (sem encaminhamento de mouse/touch pelo PC — zero polling/IPC; teclado PC leve orientado a eventos + Gamepad HID passivo):**
  - **Linux (`AppImage` x86_64):** `libusb-1.0` + FFmpeg VA-API + cache `VASurfaceID → EGLImageKHR` DMA-BUF + Wayland `wp_tearing_control_v1` (ASYNC) + SDL2 + PipeWire/PulseAudio (**`Host 0,44 ms` / `swap 0,12 ms`** medido!).
  - **Windows (`exe` x64 estático, zero DLLs externas, Win7 SP1+):** Win32 + `libusb` + FFmpeg HEVC + `SetMaximumFrameLatency(1)` + `IDXGISwapChain2` waitable + cache `ID3D11VideoProcessorInputView` + cascata `D3D11 -> D3D9Ex -> GDI` + WinMM + XInput HID.

---

## 2. Mapa do Repositório

```text
/home/nayorauraxx/Desktop/dex2.0/
├── CLAUDE.md                        # Este documento (contexto + regras + comandos)
├── README.md / CHANGELOG.md         # Documentação pública e histórico de versões
├── acoes/
│   └── varredura-de-bugs-e-codigo-lixo.md  # Checklist de auditoria & blocos protegidos H1–H7
├── common/                          # Headers C11 compartilhados entre Linux e Windows
│   ├── exd_common.h                 # Structs comuns, viewport, exd_fps_meter_t (janela 500ms)
│   └── android_input.h              # Tabelas AKEY_*, AMETA_*, D-pad->HAT, mapeamento viewport
├── tests/
│   └── test_common_c.c              # Testes headless C11 (compilados com GCC Linux e MinGW/Wine)
├── android-daemon/                  # App Android (Kotlin, minSdk 31, Shizuku uid=2000)
│   └── app/src/
│       ├── main/aidl/.../IPrivilegedDisplayService.aidl
│       ├── main/java/com/nayrdev/exynosdisplay/
│       │   ├── MainActivity.kt               # UI de controle (3 modos display, 3 rotas áudio, bitrate)
│       │   ├── MirrorForegroundService.kt    # Orquestrador do pipeline vídeo/áudio/USB/energia
│       │   ├── PrivilegedDisplayService.kt   # Shizuku UserService uid=2000 (VD, AOSP Desktop, HID, Áudio, 120Hz)
│       │   ├── HevcLowLatencyEncoder.kt      # MediaCodec Exynos MFC HEVC (default 120 Mbps VBR)
│       │   ├── UsbAoaTransport.kt            # USB Bulk IN/OUT, TxPoolQueue dual-priority, pad ZLP 512B
│       │   ├── Protocol.kt                   # Espelho Kotlin do protocolo binário EXDX (24B LE)
│       │   ├── UsbAttachActivity.kt          # Trigger 0ms automático ao plugar cabo USB AOA
│       │   ├── ShizukuBridge.kt              # Bind síncrono/assíncrono do UserService Shizuku
│       │   ├── ExynosXclipseValidator.kt     # Hardware gate estrito Exynos + Xclipse
│       │   ├── AndroidHelpers.kt             # Extensões compartilhadas (BT audio types, UsbAccessory)
│       │   ├── BenchmarkOverlay.kt           # HUD opcional de medição de latência
│       │   ├── DesktopRecentsCloseOverlay.kt # Botão "✕ Fechar" no display AOSP Desktop p/ fechar menu ||| (RecentsActivity)
│       │   └── SelfTest.kt                   # Teste de hardware no celular via app_process (--bench120, --aosp-desktop)
│       └── test/java/.../ProtocolAndPoolTest.kt  # Testes unitários JVM + stress test de fila TX
├── linux-receiver/                  # Receptor desktop Linux C11 + AppImage
│   ├── include/{protocol.h, receiver.h}
│   ├── src/{main.c, aoa_handshake.c, usb_stream.c, decoder_vaapi.c, audio_linux.c, input_forwarder.c}
│   ├── scripts/build_appimage.sh    # Gera dist/ExynosXclipseReceiver-x86_64.AppImage
│   └── udev/99-exynos-custom-dex.rules
├── windows-receiver/                # Receptor Windows 7–11 C11 (cross-compile LLVM-MinGW)
│   ├── include/win_receiver.h
│   ├── src/{main_win.c, aoa_win.c, usb_stream_win.c, decoder_win.c, audio_win.c, input_win.c}
│   └── build_windows.sh             # Gera dist/ExynosXclipseReceiver-win64.exe
├── dist/                            # Artefatos de build locais (nomes canônicos)
└── release-bundle/                  # Pacote pronto para distribuição/release
```

---

## 3. Como Cada Subsistema Funciona

### 3.1. Hardware Gate (`ExynosXclipseValidator.kt`)
Bloqueia a execução em dispositivos que não sejam Samsung Exynos com GPU AMD Xclipse (evita falhas de encoder específico `c2.exynos.hevc.encoder`).

### 3.2. Os 3 Modos de Display (`Protocol.DISPLAY_MODE_*`)
Selecionáveis na UI do app e alternáveis **ao vivo** (sem desconectar o cabo USB):

1. **`Nativo` (`DISPLAY_MODE_NATIVE = 0`):**
   - Espelha diretamente o **Display 0** do celular via `VirtualDisplayConfig.Builder` (`VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR`, `targetHz = 0` para seguir o pacesetter VSync do Display 0 a 120 Hz exatos).
   - Não altera resolução, DPI nem rotação do aparelho. Acompanha rotação automática do celular.
2. **`16:9 Full` (`DISPLAY_MODE_16X9 = 1`):**
   - Modo estilo SmartView: força `Display 0` para `1080x1920` com rotação travada em landscape (`1920x1080`) via `IWindowManager.setForcedDisplaySize` + `freezeDisplayRotation` (fallback `wm size` / `wm user-rotation`).
   - Restaura resolução e rotação originais automaticamente ao parar, desconectar ou trocar de modo.
3. **`Desktop AOSP` (`DISPLAY_MODE_AOSP_DESKTOP = 2`):**
   - **Invoca o Modo Desktop AOSP / Samsung One UI 9 completo em TODAS as janelas (`v0.4.1`):** usa display secundário **`overlay_display_devices = "1920x1080/200,external,disable_window_interaction"`** (`Display.TYPE_EXTERNAL` + `FLAG_EXTERNAL_DEX_HOSTING` + `FLAG_NOT_TOUCHABLE`) + **`settings put system dex_on_external_display 1`** + **`wm set-multi-window-config --supportsNonResizable 1 --respectsActivityMinWidthHeight -1`** + **`applyFreeformWindowingMode(ovId)`** (`DefaultTaskDisplayArea mode=FREEFORM`, `Task name=Desk`), espelhado zero-copy no `HevcLowLatencyEncoder` (`VirtualDisplayConfig.Builder.setDisplayIdToMirror(ovId)`). Isso ativa a barra de múltiplas abas do **Samsung Internet (`TabBarLayout`)**, layouts desktop de navegadores/apps e janelas freeform até em apps não-redimensionáveis. *(Nota hardware One UI 9: `Display.TYPE_EXTERNAL` aciona `DisplayModeDirector PRIORITY_LOW_POWER_MODE_MODES` no Display 0 limitando o VSync efetivo do Desktop a ~60 FPS; para 120 Hz em emuladores, usar `16:9 Full` + `⚡ Modo Performance`.)*
   - **Ocultação total da mini-janela `Sobreposição` no Display 0:** `PrivilegedDisplayService.showDesktopOverlayCoverLocked()` cria uma camada nativa `SurfaceControl` (`setColorLayer`, `#0F172A`, `z=300000 > 291000`, `NO_INPUT_CHANNEL`) no `LayerStack=0` cobrindo `(0,0)-(1080,560)`, enquanto `MainActivity` trava em retrato e desloca os botões abaixo de `560px` — eliminando 100% da mini-janela na tela do celular mesmo com a tela acesa (além do botão opcional `Apagar Tela do Celular` via `SurfaceControl.setDisplayPowerMode(0)`).
   - **Trava rígida de FPS (`120 Hz Fixo` / `60 Hz Fixo`) + economia adaptativa OFF:** `setLockRefreshRate(targetHz)` desliga automaticamente economia adaptativa (`cmd power set-adaptive-power-saver-enabled false` + `set-mode 0`), adquire tokens de hardware Samsung `IDisplayManager.acquireRefreshRateMinLimitToken` + `MaxLimitToken`, fixa `secure.refresh_rate_mode` (`2` para 120 Hz, `0` para 60 Hz), `setRefreshRateSwitchingType(0)` e `set-user-preferred-display-mode` — restaurando tudo ao parar.
   - **Fechamento do menu `|||` (`RecentsActivity`) sem ANR:** resolvido via `IActivityTaskManager.removeTask(taskId)` (`<1 ms`) em 3 camadas: botão flutuante **`✕ Fechar`** (`DesktopRecentsCloseOverlay`) no próprio display AOSP Desktop (mouse BT/USB/PC), atalhos no input PC (`ESC`/`BACK`/`HOME`/`META`/botão direito/clique fora) e botão no app do celular.
   - **Trava no Menu do App (Display 0):** modo imersivo no `MainActivity`, bloqueio de Voltar (`OnBackInvokedCallback` + `onBackPressed`) e retorno automático ao `Display 0` (`setLaunchDisplayId(0)` + fallback `uid=2000` `am start --display 0`), sem `LockTaskMode`.
   - **Zero teclado na tela (IME):** `IWindowManager.setDisplayImePolicy(displayId, DISPLAY_IME_POLICY_HIDE)` + `show_ime_with_hard_keyboard=0`, `keyboard_dex=0`, `touch_keyboard=0`.
   - **Roteamento de entrada dinâmico:** mouses/touchpads BT/USB conectados ao celular são roteados para `overlay:1` via `InputManagerGlobal.addUniqueIdAssociationByDescriptor()` + `InputDeviceListener` em `exynos-input-watch`.
   - **FPS constante real (`120 Hz` / `60 Hz`) + `⚡ Modo Performance (Emulador)`:** `startFramePacerLocked()` cria um pixel invisível `1x1` (`exynos-cfr-pacer`, `NO_INPUT_CHANNEL`) no `layerStack` do display ativo mantendo `~100–120 FPS` constantes no desktop; ao ativar **`⚡ Modo Performance (Emulador)`** ao vivo (`ACTION_TOGGLE_PERFORMANCE_MODE`), o app desliga o pacer (`setFramePacerEnabled(false)` — liberando a GPU Xclipse 530 para compor apenas frames reais do emulador), apaga o painel AMOLED do Display 0 (`setPhoneScreenPower(false)`), remove a camada `exynos-overlay-cover` enquanto apagado (restaurando ao acordar) e pausa o `recentsWatcher`. Também há toggle independente `Pacer FPS: CONSTANTE / SOB DEMANDA`.
   - **Auto-restauração:** ao parar, desconectar USB, trocar modo ou encerrar processo, as camadas `exynos-overlay-cover` e `exynos-cfr-pacer` são destruídas, Display 0 volta a `POWER_MODE_NORMAL`, tokens/settings de refresh rate + economia + overlay + IME + mouses voltam 100% aos valores originais.

### 3.3. Encoder HEVC (`HevcLowLatencyEncoder.kt`) & Fila TX Ultra-Curta (`UsbAoaTransport.kt`)
- Codec preferencial: `c2.exynos.hevc.encoder` (hardware MFC zero-copy via `Surface`, teto de hardware Exynos 1480 = `120 Mbps`).
- **Padrão: `120 Mbps` VBR** (opções: `60 / 80 / 100 / 120 Mbps`, VBR + QP Clamp ou CBR) com `KEY_OPERATING_RATE = fps` (evita estourar TDP/clock 240 Hz competindo com emuladores `ARMSX2`/`ARMSX3`/`Lime3DS`) e `THREAD_PRIORITY_MORE_FAVORABLE` cooperativo.
- Parâmetros críticos: `HEVCProfileMain`, `HEVCHighTierLevel51`, `KEY_MAX_B_FRAMES = 0`, QP ceiling `I<=20 / P<=22`, `configureWithFallback()` em 3 perfis (**Bloco Protegido H4**).
- **Fila TX anti-delay (`UsbAoaTransport.kt`):** `VIDEO_POOL_SLOTS = 4`, `clearQueuedVideoFrames()` ao entrar em recuperação IDR e cooldown de `350 ms` no pedido de IDR, preservando **B1** e **H5**.
- **Baixo uso de CPU para emuladores:** áudio `REMOTE_SUBMIX` em chunks de **`10 ms` (`480` frames, `100 Hz`)** cortando metade das syscalls/trocas de contexto, `recentsWatcher` em `800 ms`, e `MainActivity` com `setTextIfChanged` + pausa total de redesenho quando a tela do celular está apagada.

### 3.4. Trava de 120 Hz & Mouse Suave sem Travas
- Samsung Adaptive Refresh Rate cai de 120 Hz para 60 Hz após 250 ms sem toque na tela, mesmo mexendo o mouse.
- `getNativeDisplayInfo()` varre `supportedModes` para detectar o pico real (ex.: `120 Hz`).
- `setLockRefreshRate(120)` trava `system min_refresh_rate` e `peak_refresh_rate` durante a sessão e **restaura exatamente** os valores originais ao terminar.
- `injectMouseEvent` e `injectKeyEvent` são `oneway` no AIDL, reutilizam `PointerProperties`/`PointerCoords` (zero GC) e os receptores PC fazem coalescência de hover/move a ~250 Hz.
- **Regra do usuário:** **NÃO** capturar/prender (grab) o cursor do mouse do PC dentro da janela do celular.

### 3.5. Protocolo USB AOA 2.0 (`EXDX`) & Áudio Zero-Crackle
- **Header fixo de 24 bytes Little-Endian** (`Protocol.kt` <-> `linux-receiver/include/protocol.h`):
  - `magic = 0x58445845 ("EXDX")`, `version = 1`, `type`, `flags`, `seq` (uint32), `payload_len` (uint32), `timestamp_ns` (uint64).
- **Tipos de pacote:**
  - Phone -> Host: `0x01 VIDEO_CONFIG`, `0x02 VIDEO_FRAME`, `0x03 AUDIO_FRAME`, `0x04 HEARTBEAT_ACK`, `0x05 AUDIO_CONFIG`.
  - Host -> Phone: `0x10 HID_MOUSE`, `0x11 HID_KEY`, `0x20 CTRL_IDR_REQ`, `0x21 CTRL_BENCH`, `0x22 HEARTBEAT`, `0x2F CTRL_STOP`.
- **Sequenciamento monotônico:** `txSeq` é gravado via `Protocol.patchSeq()` exclusivamente na thread única `runTxLoop()` de `UsbAoaTransport.kt`, eliminando falsos "seq gaps" e tempestades de IDR.
- **Fila dual-priority (`TxPoolQueue`):** `priorityQueue` (Controle + Áudio) tem preempção estrita O(1) sobre `videoQueue`, e `reclaimOldestVideoSlot()` nunca rouba slots de áudio ou controle (Bug B1 corrigido + testado em JUnit).
- **Guarda USB 2.0 ZLP (`H5`):** se `totalLen % 512 == 0`, envia 1 byte extra (`0x00`) para evitar stall de Zero-Length Packet em controladores xHCI/kernel Linux/Windows.
- **Áudio Studio Lossless:** captura via `REMOTE_SUBMIX` (`uid=2000`, `48 kHz Stereo 32-bit Float`, fallback `16-bit PCM`, chunks de 5 ms = 240 frames) -> pipe -> USB Bulk IN. Troca ao vivo entre `USB (PC)`, `Celular` (alto-falante) e `Bluetooth`.

### 3.6. Receptores Linux & Windows + Medidor de FPS
- **FPS deslizante compartilhado (`exd_fps_meter_t` em `common/exd_common.h`):** ring buffer de janela `500 ms` atualizado a `4 Hz` (`250 ms`) na barra de título (2× mais responsivo e mais preciso que divisores fixos de 1 s).
- **Linux (`decoder_vaapi.c`):** VA-API -> EGL DMA-BUF zero-copy (`Path A` NV12 R8+RG88 e `Path B` `GL_TEXTURE_EXTERNAL_OES` para Intel — **H3**) + fallback software multi-core; áudio `audio_linux.c` (`prime=24ms`, `target=30ms`, `max=80ms`, fade-out de 16 samples em underrun).
- **Windows (`decoder_win.c`):** cascata `D3D11 -> D3D9Ex -> GDI StretchDIBits` (**H6**) para funcionar de Windows 11/RTX até OptiPlex 390 / Radeon HD 5450 / Windows 7 SP1; áudio `audio_win.c` (14 slots = 70 ms).

---

## 4. Toolchains & Comandos de Build e Teste

### Variáveis de Ambiente
```bash
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk
export ANDROID_HOME=/home/nayorauraxx/Desktop/dex2.0/.android-sdk
export ADB=/home/nayorauraxx/Desktop/dex2.0/.android-sdk/platform-tools/adb
export PATH="/home/nayorauraxx/.local/opt/llvm-mingw/bin:$PATH"
```

### Android (Build + Testes Unitários JVM)
```bash
cd /home/nayorauraxx/Desktop/dex2.0/android-daemon
./gradlew testDebugUnitTest assembleDebug assembleRelease
```
- APK debug: `android-daemon/app/build/outputs/apk/debug/app-debug.apk`
- APK release assinado: `android-daemon/app/build/outputs/apk/release/app-release.apk` (NUNCA usar `app-release-unsigned.apk`).

### Testes Headless C11 (`common/exd_common.h`, `android_input.h`, `exd_fps_meter_t`)
```bash
# Linux nativo (-Werror obrigatório)
gcc -std=c11 -O2 -Wall -Wextra -Werror -Icommon -Ilinux-receiver/include tests/test_common_c.c -o /tmp/test_common_linux && /tmp/test_common_linux

# Windows MinGW + Wine
/home/nayorauraxx/.local/opt/llvm-mingw/bin/x86_64-w64-mingw32-gcc -std=c11 -O2 -Wall -Wextra -Werror -Icommon -Ilinux-receiver/include -Iwindows-receiver/.deps/prefix/include tests/test_common_c.c -o /tmp/test_common_win.exe && wine /tmp/test_common_win.exe
```

### Linux Receiver (`AppImage`)
```bash
/home/nayorauraxx/Desktop/dex2.0/linux-receiver/scripts/build_appimage.sh
# Saída: dist/ExynosXclipseReceiver-x86_64.AppImage
```

### Windows Receiver (`.exe` Win7–11 estático)
```bash
/home/nayorauraxx/Desktop/dex2.0/windows-receiver/build_windows.sh
# Saída: dist/ExynosXclipseReceiver-win64.exe
```

### Testes Reais no Galaxy A55 via ADB (`uid=2000`)
```bash
$ADB install -r /home/nayorauraxx/Desktop/dex2.0/dist/exynos-xclipse-display-debug.apk
APK=$($ADB shell pm path com.nayrdev.exynosdisplay | cut -d: -f2 | tr -d '\r')

# SelfTest completo (Display 0 + KeepAwake + Áudio + HEVC 120Mbps + Mouse 120Hz)
$ADB shell CLASSPATH="$APK" app_process / com.nayrdev.exynosdisplay.SelfTest

# Benchmark comparativo 120 FPS (Adaptive vs Locked 120Hz)
$ADB shell CLASSPATH="$APK" app_process / com.nayrdev.exynosdisplay.SelfTest --bench120

# Teste do Modo Desktop AOSP (1920x1080 @ 200 DPI VirtualDisplay independente + auto-restore)
$ADB shell CLASSPATH="$APK" app_process / com.nayrdev.exynosdisplay.SelfTest --aosp-desktop
```

### Verificação Pós-Teste de Restauração 100% Limpa do Android
```bash
$ADB shell "wm size; settings get global force_desktop_mode_on_external_displays; settings get global enable_freeform_support; settings get system min_refresh_rate; settings get system peak_refresh_rate; settings get global stay_on_while_plugged_in"
```

### Sincronização Atômica dos Pacotes de Distribuição
Use sempre `cp <src> <dst>.tmp && mv -f <dst>.tmp <dst>` (evita `ETXTBSY` se um AppImage estiver montado):
- `dist/` (nomes canônicos):
  - `exynos-xclipse-display-debug.apk`
  - `exynos-xclipse-display-release.apk`
  - `ExynosXclipseReceiver-x86_64.AppImage`
  - `ExynosXclipseReceiver-win64.exe`
- `release-bundle/` e `/home/nayorauraxx/Desktop/ExynosXclipseDisplay-Release/`:
  - `ExynosXclipseDisplay-Android.apk` (cópia do `app-release.apk`)
  - `ExynosXclipseReceiver-Linux-x86_64.AppImage`
  - `ExynosXclipseReceiver-Windows-x64.exe`

---

## 5. Regras Invioláveis & Blocos Protegidos (NÃO QUEBRAR)

1. **Auto-Restauração 100% Garantida no Android:**
   - Toda configuração modificada do sistema (`force_desktop_mode_on_external_displays`, `enable_freeform_support`, `enable_non_resizable_multi_window`, `force_resizable_activities`, `min_refresh_rate`, `peak_refresh_rate`, `wm size`, `user-rotation`, `stay_on_while_plugged_in`, rota de áudio) **DEVE** ser lida e salva antes de alterada e restaurada em **todos** os caminhos de saída (`ACTION_STOP`, `USB_ACCESSORY_DETACHED`, troca de modo, erro de inicialização, `destroy()`, `ShutdownHook`).
   - Modo Desktop AOSP **NUNCA** deve mutar o Display 0 (`wm size` / `wm density` no Display 0 foi abandonado por ser instável).
2. **Blocos Protegidos (`acoes/varredura-de-bugs-e-codigo-lixo.md`):**
   - **H1:** Fallback `SurfaceControl.createDisplay` em `PrivilegedDisplayService.kt` (Android 12/13).
   - **H2:** Fallback `cmd audio set-preferred-output-device` (Android 18+).
   - **H3:** `Path B (GL_TEXTURE_EXTERNAL_OES)` DMA-BUF em `decoder_vaapi.c` (GPUs Intel Linux).
   - **H4:** `configureWithFallback()` em `HevcLowLatencyEncoder.kt` (3 perfis MFC).
   - **H5:** Padding de 1 byte em múltiplos de 512 bytes em `UsbAoaTransport.kt` (anti-stall ZLP USB 2.0).
   - **H6:** Cascata `D3D11 -> D3D9Ex -> GDI StretchDIBits` em `decoder_win.c` (Win7 / GPUs legadas).
   - **H7:** Manter backends de renderização Linux e Windows separados (não fundir com `#ifdef`).
3. **Preferências explícitas do dono do projeto:**
   - **NÃO** implementar captura/grab de mouse do PC no celular.
   - **NÃO** fazer `git push` nem publicar release sem pedido explícito.
   - **NÃO** commitar senhas, tokens, keystores ou arquivos `.android-sdk` / `.deps`.
   - Sempre manter compatibilidade retroativa com o protocolo `EXDX` (versão 1) entre APK e receptores PC.

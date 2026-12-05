# Changelog — Exynos USB Video

Todas as mudanças notáveis deste projeto são documentadas neste arquivo.

## [v0.4.1] — 2026-12-05

### Modo Desktop Completo em Todas as Janelas (`Display.TYPE_EXTERNAL` + Freeform + Não-Redimensionáveis)
- **Abas múltiplas de Desktop restauradas no Samsung Internet (`SBrowser`) e apps desktop-aware (`PrivilegedDisplayService.kt`):**
  - Alterado o display secundário do Modo Desktop AOSP para **`overlay_display_devices = "<W>x<H>/<DPI>,external,disable_window_interaction"`** (`Display.TYPE_EXTERNAL` + `FLAG_EXTERNAL_DEX_HOSTING`), em conjunto com **`settings put system dex_on_external_display 1`** (salvo e restaurado automaticamente ao parar).
  - Verificado ao vivo no Galaxy A55 (One UI 9 / Android 17): `com.sec.android.app.sbrowser` infla imediatamente a barra nativa de múltiplas abas (`com.sec.android.app.sbrowser.tab_bar.ui.TabBarLayout` / `app:id/toolbar_tab_bar`) e o escalonamento desktop (`160 dpi` / `sw1010dp w1920dp`).
- **Todas as janelas forçadas em Modo Desktop / Freeform (quando disponível):**
  - Aplicado **`wm set-multi-window-config --supportsNonResizable 1 --respectsActivityMinWidthHeight -1`** (com restauração automática via `wm reset-multi-window-config` ao encerrar) + **`applyFreeformWindowingMode(displayId)`** (`IWindowManager.setWindowingMode` / `wm set-display-windowing-mode -d <id> 5`), garantindo `DefaultTaskDisplayArea mode=FREEFORM`, `Task(Desk) mode=FREEFORM` e janelas desktop até em apps marcados como não-redimensionáveis.
- **Nota técnica de hardware (Samsung One UI 9):**
  - Quando qualquer display `Display.TYPE_EXTERNAL` (`,external`) está ativo, o `DisplayModeDirector` da Samsung emite globalmente `PRIORITY_LOW_POWER_MODE_MODES (0..60 Hz)` no Display 0, limitando o VSync efetivo do modo **Desktop AOSP** a **`~60 FPS`** no One UI 9. Para jogar emuladores em **`120 Hz` travados**, use o modo **`16:9 Full` (SmartView) + `⚡ Modo Performance`** (que não cria `TYPE_EXTERNAL`).
- **Versionamento Android:** `versionCode = 5`, `versionName = "0.4.1"`. *(Os receptores Linux AppImage e Windows `.exe` seguem com todas as otimizações `v0.4.0` intactas.)*

---

## [v0.4.0] — 2026-12-05

### Ultra-Baixa Latência no Linux & Windows (`Host 5,10 ms → 0,44 ms` medido!)
- **Receptor Linux (`decoder_vaapi.c`) — `swap` caiu de `4,12 ms` para `0,12 ms` (34× mais rápido!):**
  - **Cache persistente `VASurfaceID → EGLImageKHR + GLuint` (32 entradas):** elimina `av_hwframe_map(DRM_PRIME)`, `drmPrimeHandleToFD`, `eglCreateImageKHR`, `eglDestroyImageKHR` e `close(fd)` repetidos 120–240×/s no driver AMD `radeonsi`. Invalidação automática em troca de resolução/pool.
  - **Protocolo nativo Wayland `wp_tearing_control_v1` via `dlopen("libwayland-client.so.0")`:** ativa apresentação imediata assíncrona (`WP_TEARING_CONTROL_V1_PRESENTATION_HINT_ASYNC`) no KWin/Wayland (onde SDL2 2.32 + Mesa EGL ainda não enviam tearing hint), com fallback 100% seguro em X11/outros compositors.
  - **Eliminação de `glClear()` desnecessário** quando o vídeo preenche 100% do drawable (16:9 em tela cheia).
  - **Medição real no hardware (AMD Radeon Renoir + CachyOS KWin Wayland, 1080p @ 120 FPS):** `Host TOTAL = 0,44 ms` (`dec 0,23–0,24 ms`, `swap 0,12 ms`, `240/240` frames, `0` skipped) tanto em janela quanto em tela cheia!
- **Receptor Windows 7 SP1–11 (`decoder_win.c`) — Paridade completa com H6 intacto:**
  - **`IDXGIDevice1::SetMaximumFrameLatency(1)`** no D3D11 (reduz fila padrão de 3 frames do DWM → 1 frame em Win7–11) + **`DXGI_SWAP_CHAIN_FLAG_FRAME_LATENCY_WAITABLE_OBJECT`** + **`IDXGISwapChain2::SetMaximumFrameLatency(1)`** dinâmico em Win8.1/10/11 (fallback automático em Win7 limpo).
  - **`IDirect3DDevice9Ex::SetMaximumFrameLatency(1)`** no fallback D3D9Ex.
  - **Cache de `ID3D11VideoProcessorInputView`** por `(texture, array_slice)` (32 entradas): elimina 120 alocações/liberações COM por segundo no D3D11VA.
  - **Telemetria ao vivo completa na barra de título Windows:** `Host X ms (dec / swap | USB RTT)` igual ao Linux.

### Pipeline Zero-Copy & Zero-Allocation (PC + Android Caminho A)
- **Android — Transporte USB AOA 2.0 Direct-Syscall (`UsbAoaTransport.kt`):**
  - Substituído `FileOutputStream.write(ByteArray)` (que fatiava escritas em chunks de `8 KiB` e fazia cópia dupla Heap → buffer JNI) por **pool off-heap de `DirectByteBuffer` + `android.system.Os.write(fd, directBuf)`** direto no kernel `f_accessory` (alinhado ao `BULK_BUFFER_SIZE = 16 KiB`), com cópia nativa direta do `DirectByteBuffer` do `MediaCodec`, preservando isolamento de pools **Bug B1** e pad curto de 512 B **H5**.
- **Android — Tuning Hardware Exynos MFC (`HevcLowLatencyEncoder.kt`):**
  - Consulta dinâmica de `supportedVendorParameters` no `c2.exynos.hevc.encoder` ativando as chaves validadas no silício do Galaxy A55: `disable-dfr=1` (sem queda dinâmica de FPS no MFC), `ref-pframes=1` (menor banda DPB/latência) e `weighted-prediction=0` (encode mais rápido) — elevando o teste CFR estático no A55 para **`119,9 FPS | 0,07 Mbps`**! *(Mantendo **HEVC 1080p @ 120 Mbps** intacto; `llwfd-mode=1` verificado e evitado por exigir HWC writeback exclusivo.)*
- **Receptores Linux & Windows — Ring Pool Zero-Alloc (`usb_stream.c` / `usb_stream_win.c` + decoders):**
  - **Pool `AVBufferRef` pré-alocado (`PKT_POOL_CAP = 12`):** zero `malloc`/`free` por frame e zero cópia dupla entre a fila RX e `avcodec_send_packet()`.
  - **Detector rápido Annex-B VPS (`exd_hevc_has_vps()` em `common/exd_common.h`):** elimina `malloc` + `2× memcpy` extras nos keyframes IDR quando o Android já inclui VPS/SPS/PPS inline.
  - **Bulk IN `12 × 32 KiB` + fast-path zero-copy single-URB** (despacha pacotes contíguos direto do URB sem copiar para `payload_buf`) + **pool pré-alocado de 8 transfers Bulk OUT** (zero `malloc`/`libusb_alloc_transfer` por pacote).

### Alívio para Emuladores & Remoção do Controle Mouse/Touch pelo PC
- **Removido controle de Mouse e Touch pelo PC (`input_forwarder.c`, `input_win.c`, `UsbAoaTransport.kt`, `MirrorForegroundService.kt`, `PrivilegedDisplayService.kt`, `IPrivilegedDisplayService.aidl`):**
  - Eliminados polling de mouse a `500 Hz`, pacotes `EXD_PKT_HID_MOUSE`, modo `-t/--touch-mouse` (`RightCtrl+T`) e toda a carga de Binder IPC `injectMouseEvent` no Android (mouse/controle Bluetooth/USB no celular continuam com roteamento nativo para o Desktop!).
  - Mantidos apenas atalhos locais da janela (`F11`/`RightCtrl+F/B/R/Q`), teclado PC leve orientado a eventos (`0` pacotes/s parado) e Gamepad AOA HID passivo.
- **Áudio USB inteligente (`MirrorForegroundService.kt` + `Protocol.isSilentPcmChunk`):**
  - **Zero-packet silence skip (hangover de `100 ms`):** pula 100% dos pacotes USB/cópias de áudio quando há silêncio digital puro (acorda em `0 ms` no primeiro sample).
  - **`⚡ Modo Performance (Emulador)` alterna áudio USB ao vivo para `16-bit 48 kHz LPCM` (`1,54 Mbps` — metade da banda/cópias)** mantendo **`32-bit Float Studio Lossless` (`3,07 Mbps`)** no modo normal, sempre em **1080p HEVC nativo**.
- **Documentado Roadmap do Caminho B** ([acoes/roadmap-transporte-ncm.md](acoes/roadmap-transporte-ncm.md)) para futuro transporte USB NCM (`280–335 Mbps`).

---

## [v0.3.0] — 2026-12-05

### Adicionado
- **Modo Desktop AOSP do Google nativo completo (`1920×1080 @ 200 DPI`, zero root):**
  - Ativa o ambiente **Desktop Windowing / One UI 9** completo (`desktopExternalDisplayIds`, criação automática de `Task name=Desk`, barra de título superior com minimizar/maximizar/fechar via `freeform_caption_type=1` e apps abertos na barra de tarefas `DexTaskbarWindow`), espelhado em zero-copy a até **`120 Hz`** diretamente para o encoder HEVC MFC (`exynos-aosp-mirror`).
  - **Mini-janela `Sobreposição` 100% oculta na tela do celular:** combina flag `disable_window_interaction` (`FLAG_NOT_TOUCHABLE`) com uma camada nativa `SurfaceControl` (`exynos-overlay-cover`, `z=300000 > 291000`, sem canal de toque) cobrindo a faixa superior do Display 0 enquanto o menu do app fica logo abaixo — zero mini-janela visível mesmo com a tela acesa.
  - **Trava do celular no menu do aplicativo (`Display 0`):** modo imersivo no `MainActivity`, bloqueio do botão Voltar (`OnBackInvokedCallback` Android 13–17 + `onBackPressed`) e retorno automático ao `Display 0` sem afetar os apps abertos no monitor Desktop.
  - **Fechamento instantâneo do menu das 3 listras verticais (`|||`, `RecentsActivity`) sem ANR:** resolvido via `IActivityTaskManager.removeTask()` (`<1 ms`) em 3 camadas — botão flutuante **`✕ Fechar`** (`DesktopRecentsCloseOverlay`) direto no monitor Desktop (funciona com mouse Bluetooth, hub USB ou PC), atalhos no input do PC (`ESC`/`BACK`/`HOME`/`Win`/botão direito/clique externo) e botão no app do celular.
  - **Teclado virtual na tela (IME) 100% suprimido no Desktop:** `IWindowManager.setDisplayImePolicy(HIDE)` + desativação temporária de `show_ime_with_hard_keyboard`, `keyboard_dex` e `touch_keyboard` (tudo restaurado automaticamente ao parar).
  - **Roteamento automático de mouses Bluetooth/USB conectados ao celular:** associa mouses externos ao display Desktop via `InputManagerGlobal.addUniqueIdAssociationByDescriptor()` + detecção hot-plug (`exynos-input-watch`) e restaura para o Display 0 ao encerrar.
- **Trava rígida de taxa de atualização (`120 Hz Fixo` / `60 Hz Fixo`) + Economia Adaptativa OFF automática:**
  - Elimina quedas de `120 ↔ 60 Hz` da Samsung durante uso de mouse ou jogos: desliga automaticamente a economia adaptativa (`cmd power set-adaptive-power-saver-enabled false`), aplica tokens de hardware `IDisplayManager.acquireRefreshRateMinLimitToken` / `MaxLimitToken`, fixa `secure.refresh_rate_mode` e desabilita troca dinâmica — com 100% de restauração automática ao desconectar.
- **Pacer nativo de FPS constante (`exynos-cfr-pacer`) + `⚡ Modo Performance (Emulador)`:**
  - **Pacer `1x1` invisível (padrão no Desktop):** garante fluxo constante a `120 Hz` ou `60 Hz` sem cair para `2 FPS` em telas paradas ou oscilar entre pacotes de mouses Bluetooth (~`0,12 Mbps` parado).
  - **`⚡ Modo Performance (Emulador)` (1 toque ao vivo sem desconectar o USB):** desliga o pacer (`setFramePacerEnabled(false)`) para a GPU Xclipse 530 compor apenas frames reais de emuladores pesados (`Xenolith`, `ARMSX2`, `ARMSX3`, `Lime3DS`), apaga o painel AMOLED do celular (`SurfaceControl.setDisplayPowerMode(OFF)`, zero burn-in/calor, com escudo contra toques acidentais) e pausa o `recentsWatcher`. Inclui toggle independente **`Pacer FPS: CONSTANTE / SOB DEMANDA`**.
- **Qualidade padrão elevada para `120 Mbps` VBR + QP Clamp (`I<=20 / P<=22`)** no hardware MFC (`c2.exynos.hevc.encoder`).
- **Documentação técnica (`CLAUDE.md`) e suíte de testes automatizados:**
  - Testes unitários C11 compartilhados (`common/` + `tests/test_common_c.c`, validados em Linux GCC e MinGW/Wine) e testes JVM Android (`ProtocolAndPoolTest.kt`).

### Corrigido & Otimizado (Latência, Áudio, CPU/GPU e Limpeza)
- **Redução drástica de latência em jogos e fim de espiral de IDR a `120 Mbps`:**
  - Fila TX de vídeo reduzida de `8` para **`4` slots** em `UsbAoaTransport.kt` + `clearQueuedVideoFrames()` e cooldown de `350 ms` no pedido de IDR, preservando isolamento estrito de pools (**Bug B1**: áudio e controle nunca perdem slots sob saturação USB) e preservação de keyframes IDR na fila.
  - Fila de pacotes nos receptores Linux e Windows reduzida de `32` para **`8`**.
  - **Receptor Linux (`decoder_vaapi.c` + `input_forwarder.c`):** removido `glFlush()` redundante antes de `SDL_GL_SwapWindow()`, `SDL_GL_SetSwapInterval(0)` reaplicado ao alternar tela cheia (`F11`), detalhamento ao vivo na barra de título (**`Host X ms (dec / swap | USB RTT)`**) e taxa de polling do mouse PC dobrada de `250 Hz` para **`500 Hz` (`2 ms`)** (também aplicado em `windows-receiver/src/input_win.c`, junto com `VK_LWIN`/`VK_RWIN` → `AMETA_META_ON`).
  - **Cliques reais de janela no Desktop:** `PrivilegedDisplayService.injectMouseEvent()` agora sintetiza `ACTION_BUTTON_PRESS`/`ACTION_BUTTON_RELEASE` com `setActionButton()` preservando arrastos combinados; adicionada trava `isSwitchingMode` contra race condition ao trocar de modo ao vivo.
- **Alívio de CPU/GPU para emuladores:**
  - `MainActivity` reescrita com `setTextIfChanged` / `setEnabledIfChanged` e pausa total de redesenho com tela apagada (`MainActivity` + `RenderThread` caiu de `~7%` CPU para **`0,0%`** em stream ativo).
  - Áudio `REMOTE_SUBMIX` ajustado de chunks de `5 ms` (`200 Hz`) para **`10 ms` (`480` frames, `100 Hz`)** cortando metade das syscalls/trocas de contexto, e prioridades das threads de vídeo/áudio/USB ajustadas para `THREAD_PRIORITY_MORE_FAVORABLE` (cooperativo com emuladores).
  - Fixado `exynos-aosp-mirror` que anteriormente ficava limitado em `60 Hz` ao espelhar o display Desktop (agora roda a **`120.0 Hz`**, `presDeadline 8,33 ms`).
- **Auditoria & limpeza de código morto (`acoes/varredura-de-bugs-e-codigo-lixo.md`):**
  - Removido código órfão do backend descontinuado Radxa (`decoder_rkmpp.c`, `edid_probe.sh`), unificados headers C11 comuns em `common/` (`exd_common.h`, `android_input.h`, medidor deslizante de FPS `500 ms` @ `4 Hz`) e helpers Android em `AndroidHelpers.kt`, preservando intactos os blocos protegidos `H1–H7`.

---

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

# Varredura de Bugs e Código Lixo — Protocolo Reutilizável & Histórico

> **Objetivo:** Guia permanente de auditoria técnica para o repositório **Exynos USB Video**.
> Use este documento como checklist padrão sempre que quiser fazer uma limpeza segura no código sem arriscar quebrar a qualidade do vídeo HEVC, do áudio Studio Lossless LPCM ou da compatibilidade com PCs/GPUs legadas.

---

## 1. Estilo de Varredura (Metodologia Padrão para Futuros Cleanups)

Ao rodar uma nova varredura neste projeto, seguir obrigatoriamente esta ordem:

1. **Inventário 100% completo:** listar e ler todos os arquivos-fonte de `android-daemon/`, `linux-receiver/`, `windows-receiver/` e `common/` (nunca adivinhar sem ler o arquivo inteiro).
2. **Classificar cada achado em 4 categorias:**
   - **Tabela 1 — Código Morto / Órfão / Inalcançável:** backends descontinuados, funções nunca chamadas (`grep` comprovado), campos só escritos e nunca lidos, checagens de `SDK_INT` abaixo do `minSdk`.
   - **Tabela 2 — Repetição Entre Plataformas:** lógica idêntica duplicada entre Linux C11 e Windows C11 que pode viver em `common/`.
   - **Tabela 3 — Repetição Interna & Desperdício:** trechos copiados dentro do mesmo módulo ou alocações desnecessárias em loops quentes / timers de UI.
   - **Tabela 4 — Bugs Reais & "Falsas Simplificações" (Protegidos):** bugs sutis de concorrência/memória descobertos na leitura + fallbacks defensivos que parecem inúteis em hardware novo, mas protegem hardware legado.
3. **Calcular o Risco (1 a 25) com fórmula objetiva:**
   $$\text{Risco} = \text{Probabilidade de regressão (1–5)} \times \text{Impacto no app (1–5)}$$
   - **1 – 4 (Onda 1 — Muito Baixo):** remover/simplificar imediatamente com validação automatizada.
   - **5 – 9 (Onda 2 — Moderado):** refatorar apenas com plano dedicado e testes em todas as plataformas afetadas.
   - **10 – 15 (Alto):** exige teste real em múltiplos aparelhos/versões de Android antes de mexer.
   - **16 – 25 (Crítico — NÃO TOCAR):** protegido permanentemente contra remoção.
4. **Regras de Ouro de Qualidade (Invioláveis):**
   - Nunca alterar parâmetros do encoder MFC (`c2.exynos.hevc.encoder`, VBR até 120 Mbps, HighTier 5.1, `QP I<=20/P<=22`, `0 B-frames`, `configureWithFallback`).
   - Nunca remover a guarda de pacote curto USB 2.0 (`pad = 1` em múltiplos de 512 bytes).
   - Nunca remover os caminhos de fallback de GPU (`EGL DMA-BUF Path A + Path B`, `D3D11 → D3D9Ex → GDI`, `CPU multi-core`).
   - Toda onda de limpeza **deve passar por testes headless** (Linux C11, Windows/Wine, JVM Android + stress test e `SelfTest` no aparelho quando conectado) com **zero warnings** antes de ser considerada concluída.

---

## 2. Varredura #1 — Base `v0.2.0` (2026-12-05)

### Tabela 1 — Código Morto / Inalcançável
| ID | Escopo | Resumo | Risco (1–25) | Status |
| :-: | :--- | :--- | :-: | :--- |
| **D1** | `linux-receiver/` | Backend descontinuado do Radxa ZERO 3W (`decoder_rkmpp.c`, `edid_probe.sh`, `evdev` em `input_forwarder.c`, stub em `audio_linux.c`, opção `TARGET_RADXA` em `CMakeLists.txt`) (~818 linhas) | **1 / 25** | `[x]` Concluído (Onda 1) |
| **D2** | `linux-receiver/` | Função `decoder_note_seq_gap()` e campo `usb_seq_gaps` nunca chamados | **1 / 25** | `[x]` Concluído (Onda 1) |
| **D3** | Android + Linux + Win | Campos gravados e nunca lidos (`latest_phone_ts_ns`, `latest_decode_ms`, `pad_dirty`, `bytesEncoded`, `flip_model`, `hw_id`, `gpuVendor`; `underruns`/`overruns` agora logados no `--verbose`) | **1 / 25** | `[x]` Concluído (Onda 1) |
| **D4** | `android-daemon/` | Checagens inalcançáveis `SDK_INT >= P / Q / S` (projeto já exige `minSdk = 31`) | **2 / 25** | `[x]` Concluído (Onda 1) |
| **D5** | Linux + Android | Strings antigas hardcoded (`"Galaxy A55"`, `"Exynos Xclipse Display"`) alinhadas para `"Exynos USB Video"` / `"Samsung Galaxy (Exynos Xclipse)"` | **1 / 25** | `[x]` Concluído (Onda 1) |

### Tabela 2 — Repetições Entre Plataformas (Linux ↔ Windows)
| ID | Escopo | Resumo | Risco (1–25) | Status |
| :-: | :--- | :--- | :-: | :--- |
| **R1** | `usb_stream*.c` | Motor `libusb` Bulk IN/OUT + parser `EXDX` (~90% idênticos, ~290 linhas) | **8 / 25** | `[ ]` Pendente (Onda 2) |
| **R2** | `aoa_*.c` | Handshake AOA 2.0 + descritor HID Gamepad 13B (~280 linhas) | **8 / 25** | `[ ]` Pendente (Onda 2) |
| **R3** | `input_*.c` → `common/android_input.h` | Tabela `AKEY_*`, `AMETA_*`, `exd_dpad_to_hat()` e `exd_map_viewport_norm()` unificados | **3 / 25** | `[x]` Concluído (Onda 1) |
| **R4** | `decoder_*.c` | Cálculo aspect-ratio + fila circular + CSD prepend + janela FPS | **6 / 25** | `[ ]` Parcial (enqueue unificado via I7; Onda 2 opcional) |
| **R5** | `receiver.h` / `win_receiver.h` → `common/exd_common.h` | Structs comuns (`exd_viewport_t`, callbacks, protótipos AOA/USB) unificados | **4 / 25** | `[x]` Concluído (Onda 1) |

### Tabela 3 — Repetições Internas & Melhorias
| ID | Escopo | Resumo | Risco (1–25) | Status |
| :-: | :--- | :--- | :-: | :--- |
| **I1** | Android (3 arquivos) | Extração de `EXTRA_ACCESSORY` unificada em `Intent?.getUsbAccessoryExtra()` | **2 / 25** | `[x]` Concluído (Onda 1) |
| **I2** | Android (2 arquivos) | Lista `BT_AUDIO_TYPES` compartilhada entre `MainActivity` e `PrivilegedDisplayService` | **4 / 25** | `[x]` Concluído (Onda 1) |
| **I3** | `MainActivity.kt` | Eliminada alocação de 3 novos `GradientDrawable` a cada 500 ms no `ticker` | **2 / 25** | `[x]` Concluído (Onda 1) |
| **I4** | `MirrorForegroundService.kt` | Texto da notificação centralizado em `updateActiveNotification()` (eram 5 cópias) | **1 / 25** | `[x]` Concluído (Onda 1) |
| **I5** | `decoder_vaapi.c` | Unificar upload Y-plane + buffer reutilizável UV no modo `--sw-decode` | **6 / 25** | `[ ]` Pendente (Onda 2) |
| **I6** | `decoder_win.c` | Extrair `pack_nv12_planes()` e `transfer_hw_to_nv12()` | **5 / 25** | `[ ]` Pendente (Onda 2) |
| **I7** | `decoder_vaapi.c` + `decoder_win.c` | Helper `enqueue_packet_locked()` unificando `configure` e `submit_packet` | **3 / 25** | `[x]` Concluído (Onda 1) |
| **I8** | `main_win.c` + `input_win.c` | Removido despacho duplicado em `WM_KEYDOWN`, `goto cleanup;` no `WinMain` e helper `win_mouse_btn_mask()` | **4 / 25** | `[x]` Concluído (Onda 1) |
| **I9** | `PrivilegedDisplayService.kt` | Cache de `WindowManagerGlobal` nos 4 métodos de aspect/rotação | **6 / 25** | `[ ]` Pendente (Onda 2) |

### Tabela 4 — Bug Prioritário Corrigido & Blocos Protegidos (NÃO REMOVER)
| ID | Escopo | Resumo | Risco (1–25) | Status |
| :-: | :--- | :--- | :-: | :--- |
| **B1** | `UsbAoaTransport.kt` | **BUG CORRIGIDO:** sob saturação USB, `sendVideoFrame()` podia puxar slot de áudio (`isAudioSlot=true`) da `txQueue` e devolvê-lo pro `freePool` de vídeo (vazando slots entre pools). Corrigido com `reclaimOldestVideoSlot()` isolando vídeo, áudio e controle + stress test JUnit headless. | **8 / 25** | `[x]` Corrigido + Testado |
| **H1** | `PrivilegedDisplayService.kt` | Fallback `SurfaceControl.createDisplay` (Android 12/13) | **15 / 25** | `[!]` Protegido |
| **H2** | `PrivilegedDisplayService.kt` | Fallback `cmd audio set-preferred-output-device` (Android 18+) | **12 / 25** | `[!]` Protegido |
| **H3** | `decoder_vaapi.c` | `Path B (GL_TEXTURE_EXTERNAL_OES)` DMA-BUF (GPUs Intel Linux) | **16 / 25** | `[!]` Protegido |
| **H4** | `HevcLowLatencyEncoder.kt` | `configureWithFallback()` (3 perfis de encoder Exynos MFC) | **20 / 25** | `[!]` Protegido |
| **H5** | `UsbAoaTransport.kt` | Padding de 1 byte em múltiplos exatos de 512B (anti-stall ZLP USB 2.0) | **20 / 25** | `[!]` Protegido |
| **H6** | `decoder_win.c` | Camadas `D3D9Ex` + `GDI StretchDIBits` (OptiPlex 390 / HD 5450 / Win7) | **25 / 25** | `[!]` Protegido |
| **H7** | `decoder_vaapi.c` / `decoder_win.c` | Manter backends de renderização Linux e Windows separados (não fundir com `#ifdef`) | **20 / 25** | `[!]` Protegido |

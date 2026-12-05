# Roadmap Futuro — Caminho B: Transporte USB NCM / Tethering (280–335 Mbps)

> **Status:** Anotado para uma versão futura (`v0.5.0+`). Na `v0.4.0` implementamos o **Caminho A** (otimização máxima dentro do AOA 2.0 via `DirectByteBuffer` + `android.system.Os.write()` + ring pool `12 × 32 KiB`), preservando 100% da simplicidade plug-and-play sem mexer em rede.

## Por que o Caminho B existe?
- O driver de kernel Android **`f_accessory.c`** (AOA 2.0) usa buffer fixo `BULK_BUFFER_SIZE = 16384` (16 KiB) sem fila multi-URB scatter-gather DMA, impondo um teto prático de **~180–240 Mbps** no cabo USB 2.0 do Galaxy A55.
- O driver de kernel **USB NCM / RNDIS** (Tethering USB no mesmo cabo USB 2.0) usa scatter-gather DMA com múltiplos URBs em voo (`qlen = 10–32`), atingindo **280–335 Mbps reais** e RTT local `<0,5 ms` sobre UDP/TCP local.

## Benefícios potenciais
1. **+40% a +50% de throughput real** no mesmo cabo USB 2.0 (absorve picos de `120–180 Mbps` sem nunca encher a fila TX).
2. **Zero Zadig / WinUSB no Windows:** o Windows 10/11 e Linux montam NCM/RNDIS nativamente como placa de rede USB.
3. **ADB continua 100% livre** simultaneamente durante o espelhamento.

## Trade-offs a considerar
- Exige ativar Tethering USB (ou configurar via `svc usb setFunctions ncm` via Shizuku `uid=2000`).
- Não oferece o canal nativo **AOA 2.0 Kernel HID (`uhid`)** para gamepads plugados no PC (embora controles Bluetooth/USB ligados diretamente ao celular continuem funcionando normalmente).
- Manter **AOA 2.0** como padrão e oferecer **USB NCM** como modo "Turbo" selecionável nas configurações.

# MPC Remote Screen — analisi del protocollo

Questo documento riassume ciò che l'app implementa del protocollo Remote Screen della MPC
(firmware 3.10.1) e **da dove proviene ogni informazione**. Non è una specifica ufficiale.

## Fonti e livello di verifica

| Fonte | Cosa fornisce | Verifica |
| --- | --- | --- |
| Repository ufficiale [`inmusic-software/mpc-remote-screen`](https://github.com/inmusic-software/mpc-remote-screen) (tag `release/v1.5`) | Solo README, CHANGELOG ed EULA del viewer per computer: **nessun sorgente, nessuna specifica**. Conferma: porta configurabile ("per la rara MPC che ne ha bisogno"), messaggio DeviceInfo, formato audio, buffer, dropout e "latency trims", livelli di qualità, mappa degli aggiornamenti dello schermo, collegamento via Wi-Fi, Ethernet **o USB**. | Letto direttamente |
| [FAQ Akai MPC 3.10.1](https://support.akaipro.com/en/support/solutions/articles/69000885284-mpc-3-10-1-enhancements-frequently-asked-questions) | Attivazione (Preferences → Enhancements → Remote Screen), password, Allow Remote Control, Refresh Speed High/Low, Share Audio (uscita principale), **connessione non cifrata**, uso solo su reti fidate. Nessuna porta, nessun formato audio. | Letto direttamente |
| Descrizione della community `SPEC.md` di [mpc-remote-screen-viewer-gpui](https://github.com/simonas-notcat/mpc-remote-screen-viewer-gpui) (commit 44ef148) | Formato dei messaggi, autenticazione, codec di schermo e audio. L'autore riporta test riusciti con MPC reali; il repository non ha licenza, quindi **non è stato copiato codice**, solo usati i fatti tecnici. | Fonte secondaria |
| Viewer della community [MPCR](https://github.com/dromer/MPCR-translate) (licenza MIT) | Implementazione Java indipendente della stessa descrizione; usa PCM16 per l'audio e codec di schermo senza Zstandard. | Fonte secondaria, usata come controllo incrociato |
| **Questa app** | Implementazione Kotlin indipendente + server simulato Python indipendente (`tools/mock_mpc.py`). | Testata solo contro il simulatore: **da confermare sulla tua MPC** con il rapporto diagnostico |

L'EULA del viewer ufficiale vieta il reverse engineering salvo quanto consentito dalla legge. Il
viewer ufficiale **non** è stato scaricato né analizzato: tutte le informazioni vengono da documenti
pubblici. La verifica sul campo avviene osservando il traffico della tua MPC con la funzione
*Diagnostica* dell'app (interoperabilità con un dispositivo di tua proprietà).

## Trasporto

* Una sola connessione **TCP**, porta predefinita **7447** (configurabile).
* Nessuna cifratura. La password non viaggia in chiaro (prova HMAC), ma immagini, audio e comandi sì.
* Ogni messaggio: `u8 tipo`, `u32le lunghezza`, `payload`. Interi little-endian.

| Tipo | Messaggio | Direzione |
| ---: | --- | --- |
| 1 | Hello (`"RSCR"`, `u16 versione=2`, `u16 flag`, nonce 16 byte) | MPC → app |
| 2 | Auth (nonce client 16 B, prova 32 B, maschera codec schermo, estensione `0x01`) | app → MPC |
| 3 | AuthResult (`1` + prova server 32 B, oppure `0` + motivo) | MPC → app |
| 4 | ServerInit (larghezza, altezza, formato pixel, nome, rotazione, input, audio disponibile) | MPC → app |
| 5 | FrameUpdate (id, qualità, rettangoli) | MPC → app |
| 6 | Ack (id frame) — controllo di flusso | app → MPC |
| 7 | RequestFullRefresh | app → MPC |
| 8 | SetOptions (`fps` massimo, maschera codec) | app → MPC |
| 9/10 | Ping/Pong (`u64` token) — misura del RTT | entrambi |
| 11 | Bye (motivo) | entrambi |
| 12 | Input (tocchi/mouse/tasti) — **mai inviato se il controllo remoto non è abilitato** | app → MPC |
| 13 | AudioControl (`abilitato`, maschera codec audio) | app → MPC |
| 14 | AudioFormat (`u32 frequenza`, `u8 canali`, `u8 codec`) | MPC → app |
| 15 | AudioPacket (`u64` indice del primo campione, `u16` frame, dati) | MPC → app |
| 16 | DeviceInfo (modello, seriale, firmware) | MPC → app |

### Autenticazione

```
key          = PBKDF2-HMAC-SHA256(password UTF-8, "remote-screen/v1", 10000, 32 byte)
proof client = HMAC-SHA256(key, "RSCR-client" || nonceServer || nonceClient)
proof server = HMAC-SHA256(key, "RSCR-server" || nonceServer || nonceClient)
```

L'app verifica la prova del server (se il flag bit 0 di Hello la richiede) con confronto a tempo
costante e interrompe la connessione se non corrisponde. I test confrontano l'implementazione Kotlin
con `hashlib.pbkdf2_hmac`/`hmac` di Python.

### Schermo

* Rettangoli con codec: 0 raw, 1 blocco LZ4, 2 Zstandard, 3 colore pieno, 4 JPEG.
* L'app richiede `raw + LZ4 + solid + JPEG` (maschera `0x1b`), oppure senza JPEG in modalità
  "schermo senza compressione". Zstandard non è richiesto.
* Il server può scartare i bit meno significativi ("quantization drop bits"); la ricostruzione segue
  la descrizione (OR dei bit alti, poi espansione per ripetizione).
* **Non c'è un timestamp per i frame dello schermo**: l'istante viene stimato dall'arrivo meno la
  latenza dello schermo (stimata, poi calibrata con i pad).
* Risoluzione e frequenza dei frame sono quelle inviate dalla MPC (la Live II ha un display 1280×800;
  il valore effettivo viene letto da ServerInit e mostrato nell'app). L'app non le altera; in modalità
  basso consumo chiede al massimo 10 fps (SetOptions).

### Audio

* Disponibile solo con **Share Audio** attivo; la MPC lo invia "solo mentre qualcuno ascolta"
  (FAQ), quindi l'app invia AudioControl all'avvio.
* L'app richiede **solo PCM 16 bit** (maschera `0x01`): campioni identici a quelli inviati, nessuna
  compressione con perdita. Frequenza e canali sono quelli dichiarati da AudioFormat (l'app non li
  presume: compaiono nel pannello Connessione). Se si abilita "audio compresso", la MPC può scegliere
  IMA ADPCM (con perdita) o predittivo/Rice (senza perdita); entrambi sono implementati ma **non
  verificati su pacchetti reali**.
* L'indice del primo campione è un contatore del clock audio della MPC: è la base della sincronizzazione.

## Da verificare sulla tua MPC Live II (rapporto Diagnostica)

1. Hello: versione 2 e flag.
2. ServerInit: dimensioni, formato pixel, rotazione, capacità input e audio.
3. AudioFormat: frequenza, canali, codec effettivamente scelto con maschera PCM16.
4. Frame per pacchetto audio, jitter, deriva del clock, RTT.
5. Codec di schermo effettivamente usati (conteggi raw/LZ4/solid/JPEG).
6. Comportamento con hotspot del telefono e, se presente, con la rete USB.

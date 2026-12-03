# MPC Performance Studio (Android)

App Android nativa che si collega alla funzione **Remote Screen** della MPC (firmware 3.10.1) via
Wi-Fi e registra **in un unico video sincronizzato**:

* la **fotocamera** del telefono (anteriore o posteriore),
* lo **schermo della MPC** in tempo reale, in sovrimpressione o affiancato,
* l'**audio digitale dell'uscita principale della MPC** ricevuto dal flusso Remote Screen (non dal microfono).

Senza computer, schede audio, cloud o modifiche al firmware. Progetto non ufficiale, non affiliato
ad Akai Professional / inMusic.

> **Stato onesto del progetto.** Il codice è completo, compila, e la parte di protocollo, decodifica,
> sincronizzazione e scrittura dei file è coperta da test automatici **contro una MPC simulata**.
> **Non è ancora stato provato con una MPC Live II reale né su un Pixel 9 Pro**: vedi
> [Cosa è stato testato](#cosa-è-stato-testato-davvero) e [Cosa serve da te](#cosa-serve-da-te-operazioni-indispensabili).

## Contenuto del repository

| Percorso | Contenuto |
| --- | --- |
| `core/` | Modulo Kotlin/JVM puro: protocollo Remote Screen, autenticazione, decoder schermo e audio, clock e sincronizzazione, layout, muxer MP4 con recupero, writer WAV. Test JUnit. |
| `app/` | App Android (Kotlin, Jetpack Compose, Camera2, OpenGL ES 3, MediaCodec). |
| `tools/mock_mpc.py` | **MPC simulata** (Python, solo libreria standard) per test e prove senza hardware. |
| `docs/PROTOCOLLO.md` | Analisi del protocollo con fonti e livello di verifica. |
| `dist/` | APK installabile. |

## Installazione rapida

1. Copia `dist/MPC-Performance-Studio.apk` sul telefono e aprilo (consenti "Installa app
   sconosciute" per il file manager o il browser). In alternativa, da computer: `adb install dist/MPC-Performance-Studio.apk`.
2. Avvia l'app e concedi il permesso **Fotocamera** (il microfono viene chiesto solo se lo attivi o per la calibrazione).

L'APK è firmato con una chiave di sviluppo: se in futuro lo ricompili con un'altra chiave, Android
chiederà di disinstallare la versione precedente (vedi [Compilazione](#compilazione)).

## Configurazione della MPC

1. **Preferences → Enhancements**: attiva *Enhancements*, poi **Remote Screen**.
2. Attiva **Share Audio** (serve per l'audio digitale).
3. Lascia **Allow Remote Control** spento se non ti serve. Anche nell'app il controllo remoto è
   spento per impostazione predefinita e non viene mai riattivato automaticamente.
4. *Refresh Speed*: **High** per un display fluido; **Low** se noti dropout audio sulla MPC (lo consiglia
   la FAQ Akai).
5. Annota l'**indirizzo IP** (overlay di Remote Screen, oppure Preferences → Wi-Fi tenendo Shift + Info)
   e la **password** (campo Password nella pagina Remote Screen; spegnere e riaccendere Remote Screen
   genera una nuova password).

## Reti supportate

| Scenario | Stato |
| --- | --- |
| MPC e telefono sullo **stesso router Wi-Fi** | Supportato. Se il Wi-Fi non ha Internet e il telefono usa i dati mobili, l'app lega comunque il socket alla rete Wi-Fi che contiene l'IP della MPC. |
| **Hotspot del telefono** (la MPC si collega al Pixel) | Supportato in teoria: la ricerca automatica scansiona anche l'interfaccia hotspot. **Da verificare** sulla tua MPC. |
| **Rete USB** | Il README ufficiale cita "WiFi, Ethernet or USB" per il computer. Se collegando la Live II al telefono via USB comparisse un'interfaccia di rete, la ricerca la includerebbe; **non è verificato** che Android la crei. |
| Ethernet | Funziona tramite il router (MPC via cavo, telefono via Wi-Fi). |

Il flusso **non è cifrato**: usa solo reti fidate e non esporre mai la porta 7447 della MPC su Internet.

## Uso

Schermata principale: in alto la pillola di stato della MPC (tocca per connetterti); in basso un'unica
barra con **Layout · cambio camera · REC · Collab · ⋯ (opzioni)** e il meter stereo. Durante la
registrazione compaiono solo il tempo e, in modalità collab, l'avanzamento. Le opzioni poco usate sono
in *Opzioni → Avanzate*.

1. **Connessione**: tocca la pillola di stato in alto → inserisci IP e password → *Connetti*, oppure
   *Cerca* (scansione della rete locale sulla porta 7447: verifica la firma `RSCR` del servizio,
   senza autenticarsi). L'app si ricollega da sola se la connessione cade e si riconnette all'avvio
   all'ultima MPC se hai scelto di ricordare la password (cifrata nel Keystore Android).
2. **Layout** (6 modelli): camera + display MPC in sovrimpressione · display MPC + camera in
   sovrimpressione · diviso orizzontale · diviso verticale · solo camera (con audio MPC) · solo display MPC (con audio MPC).
   Formato 9:16, 16:9 o 1:1.
3. **Gesture sull'anteprima**: trascina un overlay per spostarlo, pizzica per ridimensionarlo; nei layout
   divisi trascina per spostare la divisione. Con **Ritaglio** attivo, pizzica/trascina dentro
   un'immagine per ritagliarla. L'anteprima mostra esattamente la composizione registrata; i controlli
   dell'app non finiscono mai nel video (la composizione è disegnata dalla GPU direttamente nell'encoder).
4. **REC**: avvia/ferma. Il file va nella galleria (*Movies/MPC Performance Studio*); al termine compare
   *Condividi* (Instagram, YouTube, ecc.).
5. **Meter stereo** con picco, RMS, picco trattenuto e spia di clipping (2 campioni consecutivi a fondo scala).
6. **Monitoraggio** (Opzioni → Audio) per ascoltare la MPC dal telefono: spento di default, non
   influisce sulla registrazione.
7. **Microfono** (Opzioni → Audio): spento di default. *File separato* registra la voce in un WAV a parte;
   *Mixato nel video* la aggiunge alla traccia AAC del video (il WAV della MPC resta sempre senza voce).

### Suonare su una collab (Toccu, Instagram…)

Per rispondere a un video altrui suonandoci sopra con l'audio pulito della MPC:

1. Scarica il video della collab (Toccu permette di salvarlo) e nell'app tocca **"+ Suona su una collab"**
   → *Scegli dalla galleria*. L'app ne decodifica l'audio (fino a 5 minuti).
2. *Prova ascolto* per controllare volume e cuffie (meglio con filo o USB-C sul telefono; la MPC la
   senti dalle sue uscite).
3. Premi **REC**: parte il conto alla rovescia (2–8 s), poi la collab suona in cuffia e tu suoni.
   La registrazione si ferma da sola alla fine della collab (disattivabile).
4. Il file `COLLAB_aaaammgg_hhmmss.mp4` contiene **solo la tua parte** (camera, schermo MPC, audio MPC).
   Il suo t = 0 è l'istante **misurato** in cui hai sentito il primo campione della collab: l'app
   programma l'avvio al campione leggendo i timestamp dell'uscita audio, quindi la latenza delle cuffie
   (anche Bluetooth) è compensata. Caricalo su Toccu come risposta: Toccu affianca i due video
   facendoli partire insieme, e risultano allineati.
5. **Ascolto senza ritardo**: la MPC va sentita dalla sua uscita cuffie, la collab dal telefono. Per averle
   nelle stesse cuffie serve unirle fuori dal telefono: un mini mixer per cuffie a 2 ingressi, oppure un
   cavo combinatore passivo con resistenze (uscita cuffie MPC + uscita del telefono tramite adattatore
   USB-C → jack 3,5 mm). L'opzione *Senti anche la MPC* manda in cuffia l'audio ricevuto via Wi-Fi: arriva
   con alcune decine di ms di ritardo, utile per controllare ma non per suonare (spenta di default).
   In ogni caso il file registrato resta allineato.
6. Il video originale compare in un riquadro dell'anteprima solo come guida: **non** finisce nel file.
   Anche l'audio della collab non viene registrato (lo riproduce già Toccu).
7. Se nella collab pubblicata la tua parte risultasse sfasata (ad es. se Toccu taglia l'inizio del video),
   correggi con *Allineamento con la collab* (±200 ms, passo 5 ms).

Il `_sync.json` della sessione riporta il video della collab usato, l'errore d'avvio misurato e la correzione.
Lo stesso file funziona per le risposte di Instagram che accettano un video dalla galleria e lo
affiancano all'originale (da verificare caso per caso).

### File prodotti per ogni registrazione

| File | Cartella | Contenuto |
| --- | --- | --- |
| `MPC_aaaammgg_hhmmss.mp4` | Movies/MPC Performance Studio | Composizione H.264 + AAC-LC stereo 320 kb/s |
| `…_camera.mp4` (opzionale) | stessa | Solo camera, stessa linea temporale |
| `…_display.mp4` (opzionale) | stessa | Solo display MPC, risoluzione nativa |
| `…_mpc.wav` (attivo di default) | Music/MPC Performance Studio | Audio MPC PCM 16 bit, **campioni identici a quelli ricevuti** |
| `…_mic.wav` (se microfono attivo) | stessa | Voce |
| `…_sync.json` | Download/MPC Performance Studio | Latenze usate, deriva, buchi audio, parametri: tutti i file iniziano a t = 0 |

Risoluzioni: Full HD (1080×1920, 1920×1080, 1080×1080) a 30 o 60 fps; 4K solo se l'encoder H.264 del
telefono lo dichiara supportato (l'app lo verifica e altrimenti ripiega). Bitrate: 18 Mb/s (1080p30),
~25 Mb/s (1080p60), 50–70 Mb/s (4K).

## Sincronizzazione (come funziona)

Obiettivo: il colpo sul pad ripreso dalla camera coincide con il suono nel video finale.

1. **Clock comune**: tutto è riferito a `CLOCK_BOOTTIME` del telefono (timestamp dei sensori camera
   Camera2 `REALTIME`, `AudioRecord.getTimestamp(TIMEBASE_BOOTTIME)` per il microfono, arrivo dei pacchetti di rete).
2. **Clock della MPC**: ogni pacchetto audio porta l'indice del primo campione. Un filtro a *ritardo
   minimo* sull'inviluppo inferiore di (arrivo − indice/frequenza) separa il ritardo fisso dal jitter
   di rete; la pendenza (regressione robusta su 5 minuti) misura la **deriva** in ppm. Le correzioni
   sono limitate a 2 ms/s, quindi non producono salti.
3. **Audio come clock master**: i campioni della MPC vengono scritti **senza ricampionamento**; sono i
   frame video a essere posizionati sulla linea temporale dell'audio. Così la deriva tra MPC e telefono
   sposta il video di pochi ppm (invisibile) invece di alterare il suono.
4. **Display MPC**: i suoi frame non hanno timestamp; l'istante reale = arrivo − latenza schermo.
   I frame della camera vengono trattenuti in un **anello di texture GPU** finché non sono arrivati
   tutti gli aggiornamenti dello schermo che li riguardano; poi vengono composti. Questo può ritardare
   l'anteprima di qualche decina di ms: è voluto, la priorità è la registrazione.
5. **Ritardo AAC**: il ritardo di *priming* dell'encoder AAC viene **misurato sul telefono** (impulso
   codificato e decodificato) e tolto con una *edit list* MP4, così il codec non sposta il suono.
6. **Calibrazione con i pad** (Sync → *Calibra con i pad*): per 12 secondi colpisci un pad 8–10 volte.
   Il microfono (solo durante la calibrazione) sente il colpo fisico sul pad; l'app trova lo stesso colpo
   nell'audio della MPC e misura la latenza audio; dal primo aggiornamento del display dopo ogni colpo
   misura la latenza dello schermo. Mostra la dispersione (IQR) e consigli; *Applica* salva i valori.
7. **Regolazione manuale**: due cursori ±250 ms (passo 1 ms) per audio e display. Durante la
   registrazione i valori restano fissi; il `_sync.json` li riporta per correzioni successive.

Senza calibrazione l'app usa una **stima**: latenza audio ≈ durata pacchetto + RTT/2 + 10 ms; schermo ≈ RTT/2 + 30 ms.
La stima non conosce il buffer interno della MPC: **la calibrazione è consigliata**.

## Stabilità

* Riconnessione automatica con backoff esponenziale (2 → 30 s, ±25 %); durante una caduta la
  registrazione continua (camera; display congelato) e il buco audio viene riempito di silenzio
  alla posizione corretta, così il resto resta sincronizzato.
* Errori definitivi (password errata, servizio sbagliato, versione di protocollo non supportata) fermano i tentativi.
* **Recupero registrazioni interrotte**: il muxer MP4 dell'app scrive un *journal* dei campioni; se
  l'app viene chiusa, va in crash o il telefono si spegne, al riavvio il file viene finalizzato
  (ricostruzione del `moov` senza ricodifica) e pubblicato in galleria. I WAV vengono riparati.
* Registrazione in un **servizio in primo piano** (camera e rete restano attive anche a schermo spento).
* Controllo dello **spazio libero** (avviso; arresto automatico sotto 250 MB) e dello **stato termico**
  (a temperatura elevata attiva da sola la modalità basso consumo).
* **Modalità basso consumo**: display MPC a 10 fps e camera a 30 fps, priorità all'audio. Riduce anche
  il carico sulla MPC (stesso principio del *Refresh Speed Low*).
* Indicatori: fps dello schermo, audio attivo, RTT, buchi audio della MPC, frame camera persi,
  composizioni forzate (latenza schermo oltre la memoria dell'anello), temperatura, spazio.

## Cosa è stato testato davvero

| Test | Tipo | Esito |
| --- | --- | --- |
| PBKDF2/HMAC contro Python `hashlib`/`hmac` | Automatico, reale (vettori calcolati da un'implementazione indipendente) | ✅ |
| Parser messaggi, LZ4, decodifica schermo (raw/solid/LZ4, 32 e 16 bpp, quantizzazione, sovrapposizioni) | Automatico, dati sintetici | ✅ |
| Decoder audio PCM16 (bit-exact), IMA ADPCM, Rice (round-trip con encoder di riferimento) | Automatico, dati sintetici | ✅ |
| Client completo contro la **MPC simulata** (handshake, prova del server, schermo, audio, ping, riconnessione, password errata) | Automatico, **simulato** su loopback | ✅ |
| Clock mapper: deriva +80 ppm, jitter esponenziale e stalli da 150 ms per 10 minuti → errore < 3 ms | Automatico, simulato | ✅ |
| Timeline: il frame del colpo cade sul suo campione; trim; PTS crescenti | Automatico, simulato | ✅ |
| Jitter buffer del monitor: ±200 ppm e 20 ms di jitter senza underrun | Automatico, simulato | ✅ |
| Muxer MP4: flussi H.264/AAC generati da ffmpeg, rimuxati dall'app, **validati con ffprobe e decodificati con ffmpeg** | Automatico, reale (decoder indipendente) | ✅ |
| Recupero di un MP4 interrotto senza `moov` → file valido | Automatico, reale | ✅ |
| WAV/RF64 e riparazione | Automatico, reale | ✅ |
| Layout, cover/contain, PIP, ritaglio | Automatico | ✅ |
| Modalità collab: avvio programmato al campione sui timestamp dell'uscita, ricostruzione del PCM per timestamp | Automatico | ✅ |
| Modalità collab su telefono reale con Toccu | — | ❌ da provare sul tuo Pixel (vedi sotto) |
| Compilazione APK debug e release (R8), lint Android senza errori | Build | ✅ |
| App installata su **emulatore Android 13** (x86_64, senza accelerazione hardware) collegata alla MPC simulata | Simulato | ✅ avvio, permessi, connessione e autenticazione, camera virtuale, composizione GPU, encoder H.264, muxer, pubblicazione in galleria |
| **Recupero dopo arresto forzato** dell'app durante una registrazione (sull'emulatore) | Reale su Android | ✅ al riavvio il file `.pending` è stato finalizzato, pubblicato e decodificato da ffmpeg |
| Layout "solo display MPC" (composizione guidata dal timer, senza camera) sull'emulatore | Simulato | ✅ traccia H.264 valida; l'emulatore software elabora i pacchetti con ~10 s di ritardo, quindi la misura delle latenze non è significativa |
| **Allineamento traccia AAC ↔ WAV** nel file registrato sull'emulatore (encoder AAC di Android, edit list misurata sul dispositivo) | Reale su Android, `tools/aac_vs_wav.py` | ✅ scarto 0 campioni |
| **MPC Live II reale** (protocollo, audio, schermo, hotspot, USB) | — | ❌ non eseguito: richiede la tua MPC |
| **Pixel 9 Pro** (camera 60 fps, 4K, termica, prestazioni) | — | ❌ non eseguito: richiede il tuo telefono |
| Sincronizzazione reale camera/pad/suono | — | ❌ da misurare con la calibrazione sulla tua MPC |

![L'app sull'emulatore Android collegata alla MPC simulata](docs/emulatore-mpc-simulata.png)

*Screenshot reale dell'app sull'emulatore (camera virtuale dell'emulatore) collegata alla **MPC simulata**, layout "camera + display MPC":
il quadrato bianco è il lampo che il simulatore disegna a ogni click audio.*

L'emulatore senza KVM è lentissimo (pochi fotogrammi al secondo): serve a verificare che la pipeline
Android funzioni e che i file siano validi, **non** a misurare prestazioni o latenze. Ha però già
fatto emergere e correggere quattro bug reali: SPS/PPS H.264 forniti dall'encoder solo nel buffer di
configurazione, un doppio tocco su REC durante l'avvio che creava due sessioni, la dimensione del
buffer della camera impostata in ritardo, e la chiusura della registrazione che, con audio in
ritardo, riempiva di silenzio invece di attendere i campioni reali (ora attende fino a 4 s e completa
con silenzio solo una coda breve). Nella prova con la MPC simulata il WAV della MPC è risultato PCM
16 bit 48 kHz stereo valido, il ritardo AAC misurato sul dispositivo è stato di 2048 campioni.

Per eseguire i test: `./gradlew :core:test` (richiede Python 3; i test MP4 usano ffmpeg/ffprobe se installati).

## Cosa serve da te (operazioni indispensabili)

1. Installa l'APK sul Pixel 9 Pro.
2. Sulla MPC attiva Remote Screen e Share Audio; collega telefono e MPC alla stessa rete.
3. Nell'app connettiti, poi **Opzioni → Diagnostica → Condividi** e inviami il rapporto. Contiene ciò
   che la tua MPC dichiara realmente (versione protocollo, schermo, formato audio, codec usati,
   jitter, deriva, RTT) e **non** contiene la password.
4. Fai una **calibrazione con i pad** e una registrazione di prova di 30 s battendo un pad: dimmi se
   il colpo e il suono coincidono e inviami il rapporto e il `_sync.json`.
5. Facoltativo: ripeti con l'hotspot del telefono e, se vuoi, prova a collegare la MPC al telefono via USB.

## Compilazione

Requisiti: JDK 17+ e Android SDK (platform 36, build-tools 36). Android Studio apre direttamente la cartella.

```sh
./gradlew :core:test          # test JVM (Python 3 per la MPC simulata, ffmpeg facoltativo)
./gradlew :app:assembleDebug  # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assembleRelease \
  -PreleaseStoreFile=/percorso/chiave.jks -PreleaseStorePassword=… -PreleaseKeyAlias=… -PreleaseKeyPassword=…
```

Senza chiave di rilascio, la build *release* viene firmata con la chiave di debug locale (installabile,
ma con firma diversa da quella dell'APK in `dist/`).

### Provare l'app senza MPC (simulazione)

```sh
python3 tools/mock_mpc.py --port 7447 --password test1234 --drift-ppm 50 --jitter-ms 5
```

Poi nell'app connettiti all'IP del computer con password `test1234`: compaiono uno schermo animato
1280×800 e un click ogni 0,5 s con un quadrato bianco sincronizzato (utile per provare calibrazione e
registrazione). **È una simulazione**, non la MPC.

## Architettura

```
 MPC ──TCP 7447──► RemoteScreenClient (core) ─┬─► ScreenDecoder ─► delta RGBA timestampati ─► coda ─┐
                                              └─► AudioDecoder PCM16 ─┬─► LevelMeter (meter)        │
                                                                      ├─► PlayoutBuffer ─► AudioTrack (monitor)
                                                                      ├─► AudioClockMapper (clock MPC → BOOTTIME)
                                                                      └─► RecordingSession: WAV + AAC (audio master)
 Camera2 ─► SurfaceTexture ─► StudioRenderer (GLES3): anello di texture ─► composizione ─┬─► anteprima (SurfaceView)
                                                    ▲ aggiornamenti schermo applicati    ├─► MediaCodec H.264 (composito)
                                                    │ all'istante giusto                 ├─► H.264 solo camera (opz.)
                                                                                         └─► H.264 solo display (opz.)
 Encoder ─► Mp4Writer (core, journal per il recupero) ─► MediaStore (galleria)
```

* Nessuna dipendenza commerciale; nessun NDK (non necessario: LZ4, decodifica PCM e muxer sono in
  Kotlin, JPEG via `BitmapFactory`, video via MediaCodec/OpenGL senza copie CPU dei frame).
* Nessuna registrazione dello schermo Android: la composizione è disegnata direttamente negli encoder.

## Limiti noti

* Le informazioni sul protocollo vengono da fonti pubbliche secondarie (vedi `docs/PROTOCOLLO.md`):
  vanno confermate con il rapporto diagnostico della tua MPC.
* Il timestamp del sensore camera indica l'inizio dell'esposizione; con il rolling shutter il centro
  dell'immagine è qualche ms dopo. Usa il cursore manuale se serve.
* L'orientamento della camera usa la trasformazione fornita da Android; se l'immagine risultasse
  ruotata c'è *Opzioni → Fotocamera → Correzione rotazione*.
* Durante la registrazione formato, risoluzione, fps e frequenza audio non possono cambiare.
* Il video principale contiene una sola traccia audio (MPC, con voce opzionale mixata); la voce separata è nel WAV.

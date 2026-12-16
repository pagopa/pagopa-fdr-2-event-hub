# Recovery Jobs — Guida operativa

Il servizio recupera gli eventi di pagamento mancanti in ADX, ripubblicandoli su Event Hub.

L’intervallo si riferisce alla **data dei pagamenti** e comprende entrambe le date.

I candidati vengono letti dal **database storico FDR3 (archive)**, dalle tabelle `payment` e `flow`, incluse le rispettive partizioni. L’archivio contiene esclusivamente flussi pubblicati: la discovery non applica un filtro sullo stato. I pagamenti sono associati ai flussi tramite `flow_id` e `flow_date`.

## Attivazione del deployment

Nei values Helm DEV, UAT e PROD, `recovery-jobs.deployment.replicas` è impostato a `0`, con autoscaling disabilitato. Per utilizzare le API e il worker, portare il valore a `1` nell’ambiente interessato ed eseguire il deploy; al termine delle attività riportarlo a `0`. I checkpoint rimangono in Azure Table. Prima di scalare a zero, attendere la conclusione dei job oppure metterli in pausa e verificare lo stato `PAUSED`.

## 1. Verificare una giornata

Invocare **POST `/recovery/jobs`** con il body:

```json
{
  "dateFrom": "2026-07-27",
  "dateTo": "2026-07-27",
  "dryRun": true
}
```

`dryRun: true` verifica senza inviare eventi; `false` avvia il recupero reale. Per più giorni modificare `dateTo`.

La risposta `202 Accepted` restituisce il `jobId`: indica che la richiesta è stata accettata. Ogni POST crea un nuovo job.

## 2. Verificare l’avanzamento

| API | Cosa controllare |
|---|---|
| **GET `/recovery/jobs/{jobId}`** | `status` e `nextDate`, cioè la giornata da elaborare. A completamento, `nextDate` supera `dateTo`. |
| **GET `/recovery/jobs/{jobId}/discovery/{day}`** | Esito della verifica per una giornata dell’intervallo, ad esempio `2026-07-27`. |

La discovery restituisce i candidati esaminati (`candidateCount`), assenti (`absentCandidateCount`), presenti (`presentCandidateCount`) e non risolti (`unresolvedCandidateCount`). `pageCount` e `lastFlowId` permettono di monitorare l’avanzamento.

I contatori riguardano i candidati PostgreSQL, cioè le revisioni di flusso della giornata. Un candidato può comprendere più pubblicazioni XML: viene conteggiato come assente se almeno una è assente, oppure come presente se tutte sono presenti.
La presenza è verificata in `IUV_RENDICONTATI` per giornata di pagamento e identificativo di pubblicazione (`UNIQUE_ID`), con la corrispondenza di flusso, PSP ed ente.

## 3. Recuperare i dati

Invocare nuovamente **POST `/recovery/jobs`**, con lo stesso intervallo e `dryRun: false`:

```json
{
  "dateFrom": "2026-07-27",
  "dateTo": "2026-07-27",
  "dryRun": false
}
```

Monitorare il **nuovo `jobId`** con le API precedenti. Il completamento conferma la conclusione del recupero; l’ingestione ADX va verificata separatamente.

Dopo il completamento bisogna verificare l’arrivo in ADX. Una possibile opzione è di eseguire un **nuovo dry-run sullo stesso intervallo**: attesi zero assenti e zero unresolved, a parità di candidati.


## 4. Sospendere e riprendere

| API | Comportamento |
|---|---|
| **POST `/recovery/jobs/{jobId}/pause`** | Richiede la pausa; un job attivo passa da `PAUSING` a `PAUSED` quando il worker recepisce la richiesta. |
| **POST `/recovery/jobs/{jobId}/resume`** | Rimette in coda un job `PAUSED`, conservando l’avanzamento. |

Le due API non richiedono body. I job negli stati `COMPLETED`, `COMPLETED_WITH_FAILED` o `FAILED` non ripartono tramite resume.

## Stati

### Job e discovery

| Stato | Significato / azione |
|---|---|
| `PENDING` | Job in attesa del worker. |
| `RUNNING` | Elaborazione in corso. Controllare discovery e log se l’avanzamento si arresta. |
| `PAUSING` / `PAUSED` | Pausa richiesta / raggiunta. Attendere `PAUSED` prima di riprendere. |
| `COMPLETED` | Elaborazione terminata. Nel recupero verificare anche l’arrivo in ADX. |
| `COMPLETED_WITH_FAILED` | Elaborazione terminata con candidati `UNRESOLVED` in almeno una giornata. Gli altri candidati e le giornate successive vengono elaborati. Analizzare gli item irrisolti. |
| `FAILED` | Recupero bloccato: analizzare item e log prima di creare altri job. |
| `NOT_STARTED` | Discovery della giornata non ancora avviata. |
| `DISCOVERING` / `DISCOVERED` | Discovery in corso / terminata senza irrisolti. |
| `DISCOVERED_WITH_FAILED` | Discovery terminata con almeno un candidato irrisolto. Non blocca gli altri recuperi o le giornate successive. |

### Item e invio

Gli item si consultano in `fdrrecoveryitems`, cercando il `jobId` e la giornata (es. PartitionKey eq 'jobId_2026-10-08' and Status eq 'UNRESOLVED').

`ABSENT`, `PRESENT_UNVERIFIED` e `UNRESOLVED` descrivono l’esito della discovery. 
`PENDING`, `SENDING`, `SENT`, `SKIPPED_PRESENT` e `UNCERTAIN` descrivono gli item di esecuzione dell’invio.

| Stato | Significato / azione |
|---|---|
| `ABSENT` | Almeno una pubblicazione associata al candidato è assente in ADX per la giornata; vengono recuperate soltanto quelle assenti. |
| `PRESENT_UNVERIFIED` |    Tutte le pubblicazioni selezionate risultano presenti. Il controllo non verifica la completezza di tutti i relativi pagamenti. |
| `UNRESOLVED` | Sorgente non determinabile o non utilizzabile: nessun invio per l’item. Gli altri item e le giornate successive vengono elaborati. Leggere `UnresolvedReason` e `DiagnosticDetails`. |
| `PENDING` / `SENDING` | Invio da avviare / tentativo avviato. Se persiste, controllare log e stato del worker. |
| `SENT` | Event Hub ha confermato l’invio; attendere e verificare l’ingestione ADX. |
| `SKIPPED_PRESENT` | Al controllo prima dell’invio sono stati trovati eventi in ADX; invio saltato. |
| `UNCERTAIN` | Invio dall’esito incerto, anche parziale. Confrontare i pagamenti in ADX prima di qualsiasi nuovo recupero. |

Per gli item con più pubblicazioni XML, i dettagli delle sorgenti e dei rispettivi esiti sono salvati nei campi `PublicationsJson0`, `PublicationsJson1`, ecc.; `PublicationChunks` indica il numero di parti da leggere.

## Errori e analisi

| Caso | Verifiche e azioni |
|---|---|
| `SIZE_LIMIT_EXCEEDED` | Nei dettagli verificare sorgente/blob, `Stage`, `LimitBytes` e `ObservedBytesAtLeast`. Valutare dimensione reale e memoria disponibile prima di alzare il limite. |
| `CANDIDATE_LIMIT_EXCEEDED` | Il numero di blob FDR1 con lo stesso prefisso supera il limite configurato. Controllare `xmlContainer`, `xmlPrefix`, `xmlCandidateLimit` e `xmlObservedCandidatesAtLeast` nei dettagli dell’item. Nessuna sorgente viene selezionata dall’elenco incompleto. Se i candidati sono legittimi, valutare un aumento mirato di `RECOVERY_MAX_FDR1_CANDIDATES` e creare un nuovo dry-run sulla giornata interessata. |
| Sorgente assente o identità incoerente (`NO_CANDIDATES`, `NO_MATCH`, differenze JSON) | Verificare disponibilità del blob, revisione, identificativo flusso, PSP e dominio rispetto a PostgreSQL. |
| `CONFLICTING_SESSION` | XML originali compatibili con la stessa sessione hanno contenuti decompressi differenti. Analizzare i blob coinvolti: nessuna copia viene scelta arbitrariamente. |
| `CONFLICTING_ORIGINS` | Risultano originali sia il JSON FDR3 sia gli XML compatibili. Verificare i metadati elaborate delle sorgenti. |
| `ORIGIN_UNDETERMINED` | Non è stata individuata alcuna sorgente originale utilizzabile. Non viene effettuato fallback su copie con elaborate=false. |
| `METADATA_UNRESOLVED` / `INCONSISTENT_REPORT` | Leggere il dettaglio: metadati mancanti/non validi o identità discordante tra contenitore e rendiconto XML. |
| `UNCERTAIN` o `SENDING` persistente | Correlare item di esecuzione e log tramite `jobId`, giornata e `flowId`; controllare tentativo, batch/eventi confermati e pagamenti effettivamente presenti in ADX. |
| Event Hub `server-busy` / `50002` / `102` | Throttling durante la pubblicazione: controllare capacità e metriche del namespace, traffico concorrente, retry ed esiti degli item. Non avviare job duplicati per accelerare; se serve sospendere, usare pause. Un invio incerto richiede l’analisi prevista per `UNCERTAIN`. |
| Job fermo o `FAILED` | Verificare log del worker, errori verso PostgreSQL/Storage/ADX/Event Hub, riavvii e consumo CPU/memoria. `updatedAt` da solo non misura l’avanzamento di ogni pagina. |
| HTTP `400` / `404` | Controllare body, formato date, intervallo, `jobId` e ambiente. La giornata richiesta deve appartenere al job. |
| HTTP `409` | Transizione non consentita, aggiornamento concorrente o formato job incompatibile. Rileggere lo stato e analizzare il messaggio. |
| HTTP `503` / `500` | Recupero reale disabilitato / errore del servizio: controllare configurazione e log. |

Gli irrisolti non portano il job a `FAILED`: il job conserva `hasFailures=true` anche dopo pausa o riavvio e termina l’intervallo in `COMPLETED_WITH_FAILED`. Errori tecnici e invii `UNCERTAIN` sono bloccanti. Dopo aver corretto una causa, una **nuova discovery** richiede un nuovo job: resume conserva gli item già rilevati. I job in `FAILED` non ripartono automaticamente richiedono un nuovo job per essere rivalutati.

La query di discovery deduplica le coppie `(flow_id, flow_date)` dei pagamenti della giornata, verifica l’esistenza del flusso prima del limite di pagina e legge i dettagli soltanto dei flussi selezionati. La CTE `AS MATERIALIZED` e gli `OFFSET 0` mantengono separate queste fasi. Ogni SELECT ricalcola la pagina usando `lastFlowId`. Il cursore sul solo ID presuppone ID globalmente univoci fra le partizioni.

## Configurazione operativa

| Parametro | DEV | UAT | PROD |
|---|---|---|---|
| `RECOVERY_DISCOVERY_PAGE_SIZE` | 10 | 100 | 5000 |
| `RECOVERY_JOB_PAGE_SIZE` | 10 | 10 | 10 |
| `RECOVERY_ADX_BATCH_SIZE` | 100 | 100 | 5000 |

`RECOVERY_DISCOVERY_PAGE_SIZE` indica il numero massimo di revisioni di flusso
candidate estratte dal database storico per ogni pagina della discovery di una
giornata. Il worker verifica i candidati su ADX, salva gli esiti e il checkpoint,
quindi prosegue con la pagina successiva.

`RECOVERY_JOB_PAGE_SIZE` indica il numero massimo di identificativi di job
letti da Azure Table Storage quando la coda interna del dispatcher è vuota.

La discovery ammette fino a 10.000 candidati per pagina PostgreSQL (default 100). Il batch ADX è configurato tramite `RECOVERY_ADX_BATCH_SIZE` (default 100, valori ammessi 1–10.000). 
Le letture degli item e la pagina di esecuzione restano limitate a 100. 
Il checkpoint di discovery avanza dopo il salvataggio di un prefisso contiguo della pagina PostgreSQL, anche se il turno termina prima della fine della pagina. Un retry riutilizza gli item già salvati.

`RECOVERY_ADX_BATCH_SIZE` limita le pubblicazioni confrontate in ogni richiesta ADX. 
Le richieste restano sequenziali e non vengono accorpate tra pagine PostgreSQL: con 5000 candidati e una pubblicazione
per candidato, una pagina completa può essere confrontata con una query ADX da 5000.

## Selezione delle sorgenti e pubblicazioni XML multiple

Per ogni revisione, il recupero cerca di individuare la pubblicazione originale tramite il flag elaborate.
- Se il JSON FDR3 è verificato e ha elaborate=true, viene utilizzato, purché non risultino anche XML originali compatibili.
- Se il JSON è assente o ha elaborate=false, vengono utilizzati gli XML compatibili con elaborate=true. Se sono più di uno con sessioni distinte, vengono verificati separatamente su ADX.
- Se non viene individuata alcuna pubblicazione originale, il candidato resta UNRESOLVED e non viene inviato.
- Se entrambe le sorgenti risultano originali, oppure le verifiche sono incomplete o non valide, il candidato resta UNRESOLVED.
Dopo la selezione della sorgente, il recupero verifica se la sua sessione è già presente in ADX e invia soltanto le pubblicazioni risultate assenti.

Le pubblicazioni XML senza pagamenti della giornata richiesta vengono escluse;
se nessuna contiene pagamenti pertinenti, il candidato resta `XML_NO_PAYMENTS_FOR_DAY`.

Per XML originali compatibili con la stessa sessione, la discovery confronta
l'impronta SHA-256 dei byte XML esterni decompressi (l'intero envelope SOAP).
Contenuti identici vengono trattati come copie della stessa pubblicazione: viene
scelto un solo blob. Impronte differenti generano un `CONFLICTING_SESSION`. 
Le sessioni differenti restano pubblicazioni distinte anche quando il contenuto è identico.
L'impronta viene calcolata sui byte già letti durante l'ispezione, senza ulteriori
download.

Per i nuovi item, la chiave di esecuzione `EXECUTION_PUBLICATION_<hash>` identifica
nome flusso, PSP, dominio e UUID della sessione, all'interno del job e della giornata.

Creare un nuovo job per rivalutare gli `UNRESOLVED` di una discovery precedente:
`resume` mantiene quanto già persistito.

## Totale giornaliero dei candidati

Con `RECOVERY_DISCOVERY_COUNT_ENABLED=true` il worker esegue un conteggio iniziale
per ogni nuova giornata del job, prima delle pagine di discovery. Il valore è
abilitato nei values Helm DEV/UAT/PROD di questo intervento; il default del codice,
in assenza della variabile, è `false`.


## Turni del worker, timeout e ripresa

- Ogni invocazione ha un budget cooperativo di 30 minuti: prima di iniziare altro lavoro il worker salva l'avanzamento, restituisce `outcome=YIELDED` e rilascia il lease. Il job resta `RUNNING`, senza cambiare `nextDate`; `updatedAt` viene aggiornato. Il timer riprende lo stesso job automaticamente.
- La discovery termina il confronto ADX e il salvataggio dei candidati già ispezionati prima di cedere il turno. Mantiene i limiti PostgreSQL/ADX configurati, ma può completare una parte della pagina.
- Con discovery completa, zero assenti e zero irrisolti, la giornata viene chiusa senza rileggere tutti gli item.
- Se ci sono recuperi, il cursore viene salvato nella stessa tabella `fdrrecoveryitems`, PartitionKey `jobId_YYYY-MM-DD`, RowKey `EXECUTION_DAY`. `ExaminedCandidateCount` e `LastFlowId` mostrano l'avanzamento dell'esecuzione; il controllo di pausa del job viene riletto al massimo una volta al secondo. I controlli del lease restano attivi per ogni operazione.
- Il cursore di esecuzione avanza dopo candidati completati e viene salvato a fine pagina (massimo 100 item), in pausa e al cambio di turno. Dopo un crash si può rileggere l'ultima parte non salvata: i record di pubblicazione già `SENT` o `SKIPPED_PRESENT` impediscono un nuovo invio.
- Un gruppo XML interrotto tra pubblicazioni viene ripreso dallo stesso candidato. Ogni sessione mantiene il proprio record di esecuzione; non vengono saltate le sessioni ancora da inviare.
- Un invio già `SENDING` non viene interrotto dal budget ordinario. È previsto un controllo di sicurezza a 45 minuti tra eventi/batch, prima del timeout host di un'ora. Le operazioni esterne mantengono i propri timeout: il budget è cooperativo, non una garanzia contro una chiamata esterna bloccata. Un invio parziale o dall'esito incerto resta `UNCERTAIN` e richiede verifica manuale; non viene reinviato automaticamente.
- `DISCOVERED`/`DISCOVERED_WITH_FAILED` e `remainingCandidateCount=0` descrivono soltanto la discovery. Se ci sono invii, la giornata avanza dopo la loro conclusione. I contatori di esecuzione possono ricontare una pubblicazione condivisa tra candidati in turni diversi; l'idempotenza degli invii è gestita dai record per pubblicazione.

I job `RUNNING` e i checkpoint di discovery esistenti vengono riutilizzati dopo il deploy. Non cancellare i record `EXECUTION_*` per forzare una ripartenza.

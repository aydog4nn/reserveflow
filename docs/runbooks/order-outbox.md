# Order outbox — kalıcı mesaj niyeti

## Bu aşamada yapılan değişiklik

OrderPersistenceService.save() tek PostgreSQL transaction'ında üç kayıt yazar:

```text
orders + request_idempotency + outbox_messages → COMMIT
```

Sipariş ve idempotency kaydı yazıldıktan sonra StockReservationOutboxFactory,
mevcut ReserveStockCommand DTO'sunu uygulamanın Jackson ObjectMapper'ı ile JSON'a
çevirir. OutboxMessageRepository bu gövdeyi aynı transaction içinde saklar.
JSON üretiminde veya outbox INSERT işleminde hata olursa üç kayıt da geri alınır.
saveAndFlush SQL'i veritabanına gönderir; kendi başına transaction'ı commit etmez.

Mevcut idempotency anahtarının tekrarında findExisting() çalışır. Yeni outbox
kaydı oluşturulmaz. Eşzamanlı iki istekte kaybeden transaction idempotency unique
constraint'ine takılır ve geri alınır; kazananın siparişine dönülür.

## Veri modeli

| Alan | Görevi |
|---|---|
| id | JPA tarafından üretilen sabit mesaj UUID'si |
| aggregate_id | İlgili siparişin UUID'si |
| message_type | Şimdilik RESERVE_STOCK |
| payload | Mevcut komutun JSONB gövdesi |
| created_at | Kaydın oluşturulduğu zaman |
| published_at | Broker onayı sonrasında doldurulmak üzere ayrılan alan |

Entity ilişkisi yerine aggregate_id kullanılır. Gövde oluşturulduktan sonra
aggregate_id, message_type ve payload JPA üzerinden güncellenmez. Koşullu indeks,
published_at boş olan kayıtları created_at/id sırasıyla kapsar.

## Publisher, relay ve scheduler

```text
HTTP → sipariş + idempotency + outbox → COMMIT → HTTP yanıtı
                                              (RabbitMQ çağrısı yok)
Scheduler → Relay transaction'ı → 10 bekleyen kayıt / SKIP LOCKED
          → Publisher → correlated ACK + return kontrolü
          → published_at → COMMIT
```

OutboxRabbitPublisher mevcut JSON'u ReserveStockCommand'a çevirir. Her gönderim
farklı CorrelationData kullanır; AMQP messageId ise outbox UUID'si olarak sabittir.
Persistent delivery mode kullanılır. Correlated publisher confirms, returns ve
mandatory yayını açıktır. ACK tek başına yeterli değildir: return alınırsa
mesaj yönlendirilememiştir. ACK, Inventory'nin iş kuralını tamamladığı anlamına
gelmez. Onay beklemesi varsayılan 5 saniyedir; timeout mesajın kesinlikle
gitmediğini kanıtlamaz.

OutboxRelayService ayrı bir Spring bean'idir. Transaction içinde SELECT FOR
UPDATE SKIP LOCKED ile en fazla 10 kayıt seçer; diğer worker'ın kilitlediği
kayıtları atlar. Entity değişiklikleri dirty checking ile commit'te saklanır.
Bir kayıt başarısız olursa batch'in DB değişiklikleri geri alınır. Daha önce
broker'a ulaşmış mesajlar geri çekilmez; tekrar gönderilebilir. Broker beklenirken
DB bağlantısı ve satır kilitleri tutulur; bu basit yaklaşımın throughput maliyeti
vardır. İlk hatalı kayıtlar sonraki batch'leri de aksatabilir.

OutboxPublisherScheduler relay'i transaction dışından çağırır. İlk çağrıdan önce
10 saniye, her tur tamamlandıktan sonra 5 saniye bekler. Hata loglanır ve sonraki
tur denenir. Scheduler her Order podunda ayrı çalışır; satır kilitleri işleri
paylaştırır. Bu, tek bir global scheduler veya global mesaj sırası garantisi
değildir. Sınırlı retry sayısı, exponential backoff ve DLQ henüz yoktur.

## Etkinleştirme ve eski kayıtlardan geçiş

- OUTBOX_PUBLISHER_ENABLED varsayılan false. Kapalıyken sipariş oluşturulur ama
  stok talimatı outbox'ta bekler; sipariş PENDING_STOCK kalabilir.
- Temiz yerel ortamda `.env` içine `OUTBOX_PUBLISHER_ENABLED=true` koyup Order'ı
  yeniden oluşturun: `docker compose up -d --build order`.
- Ansible Compose ve Kubernetes şablonlarında aynı ayar
  `outbox_publisher_enabled` değişkeninden alınır; varsayılan false. İnceleme
  sonrası inventory/group vars veya `--extra-vars outbox_publisher_enabled=true`
  ile seçilebilir. Uzak ortamların ayarları bu değişiklikte çalıştırılmadı.
- İzole compose.ci.yaml ve smoke_message_flow.py ortamları temiz DB kullandığı
  için yayınlayıcıyı açık başlatır.
- İlk outbox sürümünde normal producer mesajı göndermiş ama published_at boş
  kalmış olabilir. Mevcut DB'de scheduler'ı açmadan eski satırları sipariş,
  rezervasyon ve broker durumuyla birlikte inceleyin. Bütün satırları körlemesine
  silmeyin veya published işaretlemeyin. Bu geçişte otomatik backfill yapılmaz.
- V3 öncesi siparişler için otomatik outbox kaydı oluşturulmaz.

Ek ayarlar: OUTBOX_PUBLISHER_DELAY_MS (5000),
OUTBOX_PUBLISHER_INITIAL_DELAY_MS (10000),
OUTBOX_PUBLISHER_CONFIRM_TIMEOUT (5s). Diğer Order komutları ve Inventory/Payment
sonuçları bu relay'e henüz taşınmadı. Inventory inbox deduplication, bütün saga'nın
crash pencereleri ve uçtan uca exactly-once garantisi bu çalışmanın sonucu değildir.

## Test

OrderOutboxIntegrationTest gerçek PostgreSQL'de atomik üçlü kayıt, JSONB nesne
saklama, rollback ve eşzamanlı idempotency davranışını kontrol eder. Gerçek
broker'a bağlı olmadan sipariş oluşturulabildiği ve tekrarda ikinci outbox kaydı
oluşmadığı da doğrulanır.

OutboxRelayIntegrationTest ayrı PostgreSQL 17 ve RabbitMQ 4.2.9 konteynerlerinde:

- HTTP oluşturma sırasında mesaj gönderilmemesini ve relay sonrası gerçek
  broker ACK/persistent mesaj/sabit messageId davranışını;
- Queue binding yokken return alınmasını ve kaydın beklemede kalmasını;
- Routing düzeldikten sonra aynı kaydın yayınlanmasını;
- Broker ACK sonrası DB commit hatasında aynı kimlikle tekrar gönderimi;
- Başka transaction'ın kilitlediği satırın atlanıp sonradan işlenmesini;
- Batch başına 10 kayıt sınırını kontrol eder.

Publisher birim testleri NACK, timeout, exceptional future ve thread interrupt
senaryolarını kapsar. Scheduler testi gerçek zamanlama altyapısıyla kapalı
varsayılanı ve başarısız turdan sonra yeniden çağrılmayı kontrol eder.

```sh
mvn -f services/order-service/pom.xml test
```

Bu testler kullanıcının DB'sine bağlanmaz; ayrı Testcontainer'lar açar ve kapatır.
OrderOutboxIntegrationTest ayrıca yalnız özel bir `reserveflow_outbox_test`
veritabanına `-Doutbox.test.jdbc-url=jdbc:postgresql://127.0.0.1:PORT/reserveflow_outbox_test`,
`-Doutbox.test.username=test` ve `-Doutbox.test.password=test` ile bağlanabilir.
Bu seçenek tabloları temizlediğinden geliştirme/staging DB'sinde kullanılmaz.

16 Aralık 2026'da tüm Order testleri (136) ve scheduler açık üç servisli gerçek
SUCCESS/DECLINE/DELAY akışları geçti.
[Ortam, sonuçlar ve sınırlar](../evidence/2026-12-16-order-outbox.md).

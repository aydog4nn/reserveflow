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

## Sınır ve sonraki adım

Bu commit mesaj niyetini kalıcılaştıran ilk adımdır. Outbox yayınlayıcısı henüz
yoktur; OrderServiceImpl mevcut doğrudan RabbitMQ gönderimini sürdürür. HTTP
yanıtı hâlâ broker gönderim hatasını dışarı iletebilir. Doğrudan gönderilen
mesajlar için published_at doldurulmaz. Bu nedenle boş published_at sayısı şu
aşamada "broker'a gönderilmemiş mesaj sayısı" olarak yorumlanamaz.

Sonraki adımda sınırlı batch okuyan, eşzamanlı yayınlayıcıları koordine eden,
broker confirm/return sonucunu değerlendiren ve sabit messageId kullanan relay
eklenecek; doğrudan gönderim o adımda kaldırılacak. Inventory tarafının tekrar
teslimat davranışı ayrıca doğrulanacak. Diğer Order komutları ve Inventory/Payment
sonuç mesajları henüz bu outbox kapsamına dahil değildir.

V3 öncesi siparişler için geriye dönük mesaj oluşturulmaz. Yayınlayıcıya geçişte
mevcut bekleyen siparişlerin nasıl ele alınacağı ayrıca belirlenecek.

## Test

OrderOutboxIntegrationTest gerçek PostgreSQL'de şunları kontrol eder:

- Üç kaydın birlikte commit edilmesi ve JSONB'nin nesne olarak saklanması.
- Aynı isteğin tekrarında aynı sipariş ve mesaj kimliğinin korunması.
- Outbox veritabanı kısıtında hata olunca tüm kayıtların geri alınması.
- Mesaj oluşturma hatasında tüm kayıtların geri alınması.
- Mevcut doğrudan broker gönderimi hata verdiğinde mesaj niyetinin korunması.
- Aynı anahtarla eşzamanlı iki isteğin yalnız bir kayıt grubu oluşturması.

Varsayılan olarak ayrı postgres:17 Testcontainer kullanılır:

```sh
mvn -f services/order-service/pom.xml -Dtest=OrderOutboxIntegrationTest test
```

İstenirse yalnız bu test için hazırlanmış ayrı bir PostgreSQL'e
`-Doutbox.test.jdbc-url=jdbc:postgresql://127.0.0.1:PORT/reserveflow_outbox_test`,
`-Doutbox.test.username=test` ve `-Doutbox.test.password=test` ile bağlanılabilir.
Test tablolarını temizlediğinden yalnız reserveflow_outbox_test adlı veritabanını
kabul eder. Uygulamanın geliştirme veya staging veritabanında çalıştırılmaz.

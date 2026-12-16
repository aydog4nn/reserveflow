# Migration durumu

V1__create_orders_table.sql sipariş tablosunu, veri kısıtlarını ve
status/updated_at indeksini oluşturur. Ürün, rezervasyon ve ödeme
kimlikleri başka servislere ait UUID referanslarıdır; servisler arası
foreign key yoktur. V2__create_request_idempotency_table.sql, müşteri ve
anahtarın birlikte benzersiz olduğu request_idempotency tablosunu ekler;
order_id aynı servis içindeki orders tablosuna foreign key'dir.

V3__create_outbox_messages_table.sql, mesaj kimliğini, bağlı sipariş UUID'sini,
mesaj türünü ve JSONB gövdesini saklayan outbox_messages tablosunu ekler.
published_at boş olan kayıtlar için created_at/id sıralı koşullu indeks vardır.
aggregate_id domain kimliği olarak tutulur; JPA entity ilişkisi tanımlanmaz.

OrderPersistenceService.save(), siparişi, HTTP idempotency kaydını ve stok
talimatının outbox kaydını aynı transaction içinde oluşturur. Mevcut anahtarın
tekrarında yeni outbox kaydı oluşturulmaz.

Bu aşama yalnız kalıcı mesaj niyetini kaydeder. Broker onayını izleyen outbox
yayınlayıcısı ve tekrar teslimat yönetimi henüz bağlanmadı. Mevcut doğrudan mesaj
gönderme akışı sürer; published_at alanı bu aşamada boş kalır. Bu kayıt sayısı
henüz gerçek bir "broker'a teslim edilmemiş mesaj" metriği olarak kullanılamaz.

# Order outbox yayınlama doğrulaması — 16 Aralık 2026

Branch: `feature/order-transactional-outbox`. Başlangıç commit'i `1d16efa`;
doğrulanan yayınlayıcı kodu bu belgeyle aynı değişiklik grubunda kaydedilmiştir.
Ortam: ARM Mac, Java 25 ile release 21 derleme, PostgreSQL 17.11,
RabbitMQ 4.2.9. Uzak Jenkins/K3s ortamına dağıtım yapılmadı.

## Amaç ve sonuç

Sipariş oluşturmanın broker'a doğrudan yazmasını kaldırmak; commit edilmiş
outbox kayıtlarını kilitli batch ile yayınlamak ve yalnız doğrulanmış broker
kabulü/routing sonrasında published_at alanını kaydetmek.

```sh
mvn -o -f services/order-service/pom.xml -DargLine=-Xmx512m test
```

Gerçek sonuç: **136 test, 0 failure, 0 error, 0 skipped**.

- Publisher: ACK, NACK, return, timeout, exceptional future, interrupt ve bozuk
  JSON birim testleri geçti.
- Scheduler: varsayılan kapalı; etkinleştirildiğinde başarısız tur sonrasında
  gerçek scheduling altyapısı üzerinden yeniden çağrılıyor.
- Relay: gerçek broker'a yönlendirilen mesajın persistent niteliği ve sabit
  messageId'si kontrol edildi; başarılı yayın DB'de işaretlendi.
- Binding kaldırılınca mesaj return edildi, DB kaydı pending kaldı. Binding
  geri gelince aynı kayıt başarıyla gönderildi.
- Broker ACK sonrasında DB constraint hatası üretildi. published_at rollback
  edildi; sonraki turda aynı messageId ile tekrar gönderim doğrulandı.
- Başka transaction'ın kilitlediği kayıt SKIP LOCKED ile atlandı; kilit
  bırakılınca işlendi. Batch başına 10 kayıt sınırı doğrulandı.
- Sipariş/idempotency/outbox atomikliği ve eşzamanlı aynı anahtar davranışının
  önceki testleri de geçti.

## Üç servisli gerçek akış

```sh
mvn -o -DskipTests package
python3 scripts/smoke_message_flow.py
```

Üç servis ayrı Java süreçlerinde `-Xmx256m` ile açıldı. Ayrı PostgreSQL test
konteyneri 256 MB, RabbitMQ 384 MB ile sınırlandı; her iki konteyner bir CPU ile
çalıştı. Yeni, izole veritabanlarında OUTBOX_PUBLISHER_ENABLED=true kullanıldı;
uygulamanın eski veri veya altyapısına dokunulmadı.

| Senaryo | Sipariş | Başlangıç | Son onHand | Son reserved | Son available |
|---|---|---|---|---|---|
| SUCCESS, miktar 3 | CONFIRMED | 10 | 7 | 0 | 7 |
| DECLINE, miktar 3 | CANCELLED | 10 | 10 | 0 | 10 |
| DELAY, miktar 3 | CONFIRMED | 10 | 7 | 0 | 7 |

Her senaryoda rezervasyon ve ödeme kimlikleri, tutar, aynı HTTP anahtarında aynı
siparişe dönme ve terminal tekrar sonrasında değişmeyen stok değerleri kontrol
edildi. DELAY senaryosunun bekleme davranışı da kontrol edildi. Sonuç:
`PASS: three real HTTP/RabbitMQ/PostgreSQL flows`.

Tüm test Java süreçleri ve yalnız bu teste ait konteyner/volume'lar temizlendi.
Test logları yerel geçici klasörde kaldı; parolalar repoya eklenmedi.

## Yapılandırma ve sınırlar

- Yerel, deploy ve CI Compose modelleri `docker compose config --quiet` ile
  kontrol edildi. Ansible lint 23 dosyada sıfır ihlalle geçti. Yerel lint
  çalıştırıcısı Python 3.15 destek uyarısı verdi; bu, uzak deployment testi değildir.
- Normal ortamda publisher opt-in ve varsayılan kapalı. Açılmadan önce eski
  outbox satırları incelenmelidir. Kapalıyken yeni siparişler pending kalır.
- Başarı consumer işlemi değil, broker confirm ve routing kontrolüdür.
- Batch rollback'i, timeout veya crash tekrar teslimata yol açabilir. Inventory
  inbox, bounded retry/DLQ ve diğer servislerin outbox'ı bu değişiklikte yoktur.
- Broker kesintisi altında bütün saga'nın kurtarılması, yük, HA, eski verilerde
  cutover ve K3s rollout bu ölçümün kapsamına dahil değildir.

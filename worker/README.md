# Сервер кодов подключения (Cloudflare Worker)

1. Аккаунт на cloudflare.com (бесплатный), установить `npm i -g wrangler`, войти `wrangler login`.
2. Создать KV-хранилище: `wrangler kv namespace create CODES` — скопировать id в `wrangler.toml`.
3. `wrangler.toml`:
```
name = "eyespeak-access"
main = "index.js"
compatibility_date = "2024-09-01"

[[kv_namespaces]]
binding = "CODES"
id = "ВСТАВЬ_ID"

[vars]
GIST_RAW_URL = "https://gist.githubusercontent.com/ТВОЙ_ГИСТ/raw/конфиги.txt"
```
4. Деплой: `wrangler deploy`. Адрес вида `https://eyespeak-access.ТВОЙ_ПОДДОМЕН.workers.dev`.
5. Вписать адрес в `EyeAccess.kt` (константа ENDPOINT, добавить `/connect` в конец).
6. Коды добавлять вручную: `wrangler kv key put --binding=CODES "ABC123" "-"`. Значение `-` значит «свободен».
7. Посмотреть, кто к какому коду привязан: `wrangler kv key get --binding=CODES "ABC123"`.
8. Сбросить код на другое устройство: `wrangler kv key put --binding=CODES "ABC123" "-"`.

# Telefiles Web auf Cloudflare

Ein Worker liefert alles aus: die App (`../dist`), `/api/e` (anonyme Statistik + Fehlerberichte) und `/admin`.
Der Telegram-Login läuft direkt vom Browser zu Telegram – der Worker sieht ihn nie.

Einmalig (mit deinem Cloudflare-Konto):

1. `npx wrangler login`
2. `npx wrangler d1 create telefiles-stats` → die ausgegebene `database_id` in `wrangler.toml` eintragen
3. `npx wrangler d1 execute telefiles-stats --remote --file schema.sql`
4. `npm run deploy` (baut die App mit `VITE_STATS=1` und lädt hoch)
5. Admin-Schlüssel: `openssl rand -base64 33 | npx wrangler secret put ADMIN_KEY` (der aktuelle liegt in `.admin-key.txt`, nicht im Git).
   /admin fragt nach ihm und merkt sich die Anmeldung 30 Tage (Cookie mit einer Signatur, nicht dem Schlüssel).
   Neuer Schlüssel = alle bisherigen Anmeldungen ungültig.
   Optional zusätzlich: Cloudflare Access vor `/admin*` und `npx wrangler secret put ADMIN_EMAIL` – dann geht es auch ohne Schlüssel.

Lokal testen: `npm run build-app && npm run db-local && npm run dev` → http://localhost:8787 und /admin

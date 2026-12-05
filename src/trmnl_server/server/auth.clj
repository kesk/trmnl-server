(ns trmnl-server.server.auth
  "The gate in front of the human-facing pages (/ and /devices/<id>/…). The sign-in itself
   is **Cloudflare Access**, not this server: Access sits in front of trmnl.kluft.io, logs
   the visitor in (e-mail one-time PIN or an identity provider), and forwards each request
   it lets through with a signed JWT in the `Cf-Access-Jwt-Assertion` header. What this
   namespace does is *check that token*, rather than trusting that Access is there.

   That check is the point. Without it the server would be relying on a dashboard setting
   somewhere else: an Access application deleted, a path rule that doesn't cover a new
   route, or a second hostname added to the tunnel would each leave the pages — including
   the forms that move a display to another town — open to the internet with nothing to
   notice. With it, every one of those mistakes fails *closed*: a request through the
   tunnel without a valid token for this application gets a 403.

   A token is valid when it is RS256-signed by one of the team's current keys (fetched from
   `https://<team>/cdn-cgi/access/certs` and cached, see key-for), its `iss` is that team,
   its `aud` contains this application's Audience tag, and it hasn't expired. Both values
   come from the environment — `$CF_ACCESS_TEAM_DOMAIN` and `$CF_ACCESS_AUD`, in access.env
   on the Pi (see deploy/access.env.example). Neither is a secret: the team domain is in
   every sign-in redirect and the tag is inside every token. Anyone can *read* a token; only
   Cloudflare can sign one.

   The home network is still exempt when $ADMIN_TRUST_LAN is set, judged on the TCP peer
   address (see lan-peer?): the hallway display's owner reaches the same server over plain
   http on the LAN, where there is no Cloudflare in the path to sign anybody in.

   Three configuration states, as before this replaced a password:
   - **neither variable set** → no gate, with a WARN at startup and an 'auth disabled' pill.
     Running from source is a legitimate state, the same way a missing devices.edn is.
   - **set but unreadable** (one missing, or not the right shape) → enabled and broken: the
     pages stay shut except from the LAN, the service stays up so the displays keep
     updating, and an ERROR says why.
   - **both set** → every request that isn't an exempt LAN peer needs a valid token.

   The device API is untouched by all of this: /api/*, /images/* and /health stay outside
   the gate — and outside Access, through a Bypass application on those paths — since a
   display cannot sign in. They authenticate by registered MAC plus the Access-Token issued
   by /api/setup (an unrelated thing that happens to share a word)."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.tools.logging :as log])
  (:import [java.math BigInteger]
           [java.net URI]
           [java.net.http HttpClient HttpRequest HttpResponse HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.security KeyFactory PublicKey Signature]
           [java.security.spec RSAPublicKeySpec]
           [java.time Duration]
           [java.util Base64]))

;; nil when Access isn't configured at all; {:problem "..."} when it's configured but
;; unusable; otherwise {:team-domain :aud :issuer :certs-url}.
(defonce ^:private config (atom nil))

;; $ADMIN_TRUST_LAN — exempt requests coming from the home network. Off by default; see
;; trusted-peer?.
(defonce ^:private trust-lan? (atom false))

(def ^:private team-domain-pattern
  "Every Access team lives under cloudflareaccess.com. Matching it exactly, rather than
   accepting any host, is what keeps a typo — or an edit — in access.env from pointing the
   key fetch, and so the whole trust decision, at somebody else's server."
  #"[a-z0-9][a-z0-9-]*\.cloudflareaccess\.com")

(def ^:private aud-pattern
  "The Application Audience (AUD) tag, as the dashboard shows it — 64 hex characters at the
   time of writing, matched loosely so a format change doesn't lock the pages."
  #"[A-Za-z0-9]{16,256}")

(defn- now-ms [] (System/currentTimeMillis))

(defn- utf8 ^bytes [^String s]
  (String/.getBytes s StandardCharsets/UTF_8))

(defn- b64url
  "Decodes base64url, padded or not — JWTs and JWKs leave the padding off, which Java's URL
   decoder accepts."
  ^bytes [^String s]
  (.decode (Base64/getUrlDecoder) s))

;; --- The team's signing keys ------------------------------------------------------------

;; {:keys {kid PublicKey}, :fetched-at ms of the last successful fetch, :attempted-at ms of
;; the last attempt}. Replaced whole on each successful fetch, so a key Cloudflare has
;; retired stops being accepted at the next refresh rather than living until a restart.
(defonce ^:private jwks (atom {:keys {} :fetched-at 0 :attempted-at 0}))

(def ^:private refetch-min-ms
  "Floor between fetches. An unknown `kid` triggers a refetch — that's how a key rotation
   gets picked up — and since a `kid` is just a field anyone can put in a token, this is
   what stops a stream of made-up ones turning into a stream of requests to Cloudflare."
  60000)

(def ^:private keys-max-age-ms
  "How long a fetched key set is used before it is re-checked even though nothing asked
   for a new one. Cloudflare rotates keys every few weeks and keeps the old one valid for a
   while after, so a day is far inside that, and is about catching a retired key."
  (* 24 60 60 1000))

(defonce ^:private http-client
  (delay (-> (HttpClient/newBuilder)
           (.connectTimeout (Duration/ofSeconds 5))
           (.build))))

(defn- rsa-key
  "A JWK as a PublicKey, or nil when it isn't an RSA one."
  ^PublicKey [{:strs [kty n e]}]
  (when (and (= kty "RSA") (string? n) (string? e))
    (.generatePublic (KeyFactory/getInstance "RSA")
      (RSAPublicKeySpec. (BigInteger. (int 1) (b64url n)) (BigInteger. (int 1) (b64url e))))))

(defn- fetch-keys
  "GETs the team's JWKS and returns {kid PublicKey}. Throws on anything but a 200."
  [certs-url]
  (let [request  (-> (HttpRequest/newBuilder (URI/create certs-url))
                   (.timeout (Duration/ofSeconds 5))
                   (.GET)
                   (.build))
        response (HttpClient/.send @http-client request (HttpResponse$BodyHandlers/ofString))]
    (when-not (= 200 (HttpResponse/.statusCode response))
      (throw (ex-info (str "HTTP " (HttpResponse/.statusCode response))
               {:url certs-url})))
    (into {}
      (for [jwk   (get (json/read-str (str (HttpResponse/.body response))) "keys")
            :let  [kid (get jwk "kid")
                   key (try (rsa-key jwk) (catch Exception _ nil))]
            :when (and (string? kid) key)]
        [kid key]))))

(defn- refresh-keys!
  "Fetches the key set, unless another thread did within refetch-min-ms. Best-effort: on a
   failure the previous keys stay in use (Cloudflare being unreachable is no reason to
   start refusing tokens it signed an hour ago), and the failure is a WARN."
  [{:keys [certs-url]}]
  (locking jwks
    (when (> (- (now-ms) (:attempted-at @jwks)) refetch-min-ms)
      (swap! jwks assoc :attempted-at (now-ms))
      (try
        (let [fetched (fetch-keys certs-url)]
          (if (seq fetched)
            (do (swap! jwks assoc :keys fetched :fetched-at (now-ms))
              (log/info (str "Cloudflare Access: loaded " (count fetched) " signing key(s)")))
            (log/warn (str "Cloudflare Access: " certs-url " returned no usable keys"))))
        (catch Exception e
          (log/warn (str "Cloudflare Access: could not fetch signing keys from " certs-url
                      " — " (or (ex-message e) (class e)))))))))

(defn- key-for
  "The public key a token names by its `kid`, refreshing the cached set first when it's
   missing that kid or is older than keys-max-age-ms — both rate-limited by refresh-keys!.
   nil when no such key can be found, which fails the token."
  [cfg kid]
  (let [{:keys [keys fetched-at]} @jwks]
    (when (or (not (contains? keys kid))
            (> (- (now-ms) fetched-at) keys-max-age-ms))
      (refresh-keys! cfg))
    (get (:keys @jwks) kid)))

;; --- Verifying a token ------------------------------------------------------------------

(def ^:private clock-skew-s
  "Leeway on exp/nbf for the Pi's clock disagreeing with Cloudflare's."
  60)

(def ^:private max-token-chars
  "Anything longer isn't a token Cloudflare issued, and isn't worth decoding."
  16384)

(defn- decode-json [^String part]
  (json/read-str (String. (b64url part) StandardCharsets/UTF_8)))

(defn- signature-ok? [^PublicKey key ^String signed-part ^String signature]
  (let [verifier (doto (Signature/getInstance "SHA256withRSA")
                   (.initVerify key)
                   (.update (utf8 signed-part)))]
    (.verify verifier (b64url signature))))

(defn- claims-ok?
  "The checks that make a correctly-signed token valid *here*: issued by this team, for
   this application, and current. The signature alone only proves Cloudflare issued it — to
   some application, possibly another of yours (the SSH one, say), at some point."
  [cfg claims]
  (let [now-s (quot (now-ms) 1000)
        aud   (get claims "aud")
        exp   (get claims "exp")
        nbf   (get claims "nbf")]
    (and (= (:issuer cfg) (get claims "iss"))
      (boolean (some #{(:aud cfg)} (if (string? aud) [aud] (when (sequential? aud) aud))))
      (number? exp)
      (> (+ exp clock-skew-s) now-s)
      (or (nil? nbf) (and (number? nbf) (<= nbf (+ now-s clock-skew-s)))))))

(defn- verified-claims
  "A token's claims when it's valid for this application, else nil — never an exception:
   a malformed token is just a token that doesn't pass.

   The algorithm is pinned to RS256 *before* anything else is believed. A JWT names its own
   algorithm, and the classic forgery is a token that says `none`, or an HMAC keyed on the
   public key; neither gets past a check that only ever runs RSA."
  [cfg token]
  (try
    (when (and (string? token) (< (count token) max-token-chars))
      (let [[header-part payload-part signature :as parts] (str/split token #"\." -1)]
        (when (= 3 (count parts))
          (let [header (decode-json header-part)
                kid    (get header "kid")]
            (when (and (= "RS256" (get header "alg")) (string? kid))
              (when-let [key (key-for cfg kid)]
                (when (signature-ok? key (str header-part "." payload-part) signature)
                  (let [claims (decode-json payload-part)]
                    (when (and (map? claims) (claims-ok? cfg claims))
                      claims)))))))))
    (catch Exception _ nil)))

;; --- Configuration ----------------------------------------------------------------------

(defn- read-config
  "Builds the config atom's value from the two variables. See the namespace docstring for
   the three states."
  [team-domain aud]
  (let [domain (some-> team-domain str/lower-case (str/replace #"^https?://|/+$" ""))]
    (cond
      (and (nil? domain) (nil? aud))
      nil

      (not (and domain (re-matches team-domain-pattern domain)))
      {:problem (str "$CF_ACCESS_TEAM_DOMAIN must be your team's <name>.cloudflareaccess.com, "
                  "got " (pr-str team-domain))}

      (not (and aud (re-matches aud-pattern aud)))
      {:problem (str "$CF_ACCESS_AUD must be the application's Audience (AUD) tag, got "
                  (pr-str aud))}

      :else
      {:team-domain domain
       :aud         aud
       :issuer      (str "https://" domain)
       :certs-url   (str "https://" domain "/cdn-cgi/access/certs")})))

(defn load!
  "Reads the Access configuration and $ADMIN_TRUST_LAN. Called from server/start!
   alongside the other startup loads. When Access is configured, the signing keys are
   fetched in the background, so the first visitor doesn't wait on it and a slow network
   at boot doesn't hold up the displays' first polls."
  []
  (let [env (fn [k] (some-> (System/getenv k) str/trim not-empty))
        cfg (read-config (env "CF_ACCESS_TEAM_DOMAIN") (env "CF_ACCESS_AUD"))]
    (reset! config cfg)
    (reset! trust-lan? (contains? #{"true" "1" "yes"}
                         (some-> (env "ADMIN_TRUST_LAN") str/lower-case)))
    (log/info (str "Admin gate: trust-LAN=" @trust-lan?))
    (when (env "ADMIN_PASSWORD_HASH")
      (log/warn (str "$ADMIN_PASSWORD_HASH is set but no longer used — the pages are now "
                  "signed in through Cloudflare Access. Remove admin.env.")))
    (cond
      (nil? cfg)
      (log/warn (str "No $CF_ACCESS_TEAM_DOMAIN / $CF_ACCESS_AUD — / and every /devices/ page "
                  "are open to anyone who can reach this server, including the forms that "
                  "configure a display and move an existing one."))

      (:problem cfg)
      (log/error (str "Cloudflare Access is misconfigured, so the pages are shut to everything "
                   "but an exempt LAN: " (:problem cfg)))

      :else
      (do (log/info (str "Cloudflare Access: pages require a token from " (:team-domain cfg)))
        (future (refresh-keys! cfg))))))

;; --- Where the request came from --------------------------------------------------------

(def ^:private lan-v4-pattern
  "RFC1918 space: 10/8, 172.16/12, 192.168/16. Note what is *absent* — loopback. See
   lan-peer? for why that omission is the whole point."
  #"(?:10|192\.168)\..*|172\.(?:1[6-9]|2\d|3[01])\..*")

(def ^:private lan-v6-pattern
  "IPv6 unique-local (fc00::/7) and link-local (fe80::/10). Again, not ::1."
  #"f[cd][0-9a-f]{2}:.*|fe[89ab][0-9a-f]:.*")

(defn- lan-peer?
  "Whether a request's TCP peer address is on the home network.

   The peer address is the one signal here that cannot be forged: a spoofed source address
   never completes a TCP handshake, so anything that talks HTTP to us is telling the truth
   about where it is. Headers are not — X-Forwarded-Proto and Host are set by Cloudflare,
   and hanging an auth bypass on a third party's header hygiene is not a thing to do.

   **Loopback is deliberately NOT trusted, and that inversion is the entire subtlety.**
   cloudflared runs on the Pi and proxies to localhost, so every request arriving from the
   public internet has a peer address of ::1 — measured, not assumed. The intuitive
   'trust localhost' rule would therefore trust the internet and challenge the laptop in
   the next room, which is exactly backwards. Anything unrecognised falls through to
   'not LAN', so the failure direction is to ask for a token."
  [addr]
  (boolean
    (when-let [addr (some-> addr str/trim str/lower-case not-empty)]
      (let [addr (str/replace addr #"[\[\]]|%.*$" "")            ; brackets, zone id
            v4   (second (re-matches #"(?:::ffff:)?(\d{1,3}(?:\.\d{1,3}){3})" addr))]
        (if v4
          (re-matches lan-v4-pattern v4)
          (re-matches lan-v6-pattern addr))))))

(defn- trusted-peer?
  "Whether this request is exempt because it came from the home network and
   $ADMIN_TRUST_LAN says that's good enough. Off unless explicitly turned on: the failure
   mode of getting this wrong is a silent, total bypass from the internet, so it doesn't
   get to happen by default."
  [request]
  (and @trust-lan? (lan-peer? (:remote-addr request))))

;; --- The gate ---------------------------------------------------------------------------

(defn state
  "How this request gets past the gate, or why it doesn't. One of:

   - :open — Access isn't configured, so there is no gate.
   - :lan — an exempt home-network peer.
   - :access — it carries a valid Access token for this application.
   - :misconfigured — Access is configured but unusable; refused.
   - :denied — no valid token; refused.

   The LAN exemption sits *ahead* of the configuration check, so from home you can still
   reach the pages while access.env is broken. The token is read only from the header
   Cloudflare sets, never from its CF_Authorization cookie: the header is what Access adds
   to each request it has let through, and the cookie is the browser's to send anywhere."
  [request]
  (let [cfg @config]
    (cond
      (nil? cfg)              :open
      (trusted-peer? request) :lan
      (:problem cfg)          :misconfigured
      (verified-claims cfg (get-in request [:headers "cf-access-jwt-assertion"])) :access
      :else                   :denied)))

(defn allowed?
  "Whether a gate state lets the page through."
  [state]
  (contains? #{:open :lan :access} state))

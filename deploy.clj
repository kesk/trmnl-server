#!/usr/bin/env bb
;; Builds an uberjar and ships it to navet, then restarts the systemd service.
;;
;; Target: the live service — ~/trmnl-server, port 8080, unit trmnl-server.
;;
;; The device registry (devices.edn) is *not* shipped by default: the local copy is a
;; development one with placeholder MAC addresses, and overwriting a real registry
;; on every deploy would point displays at the wrong forecasts. Pass --devices to
;; push it deliberately — and note that --devices now refuses when the target already
;; has a registry, because that file is the authoritative one: displays are onboarded
;; and edited through the web pages, so it holds entries this machine has never seen,
;; with server-generated tokens that exist nowhere else. --force overrides.

(require '[babashka.process :refer [shell]]
  '[babashka.fs :as fs])

(def host "navet")
(def jar-path "target/trmnl-server.jar")
(def devices-path "devices.edn")

(def args (set *command-line-args*))
(def push-devices? (contains? args "--devices"))
(def force? (contains? args "--force"))

(def target
  {:label    "live"
   :dir      "trmnl-server"
   :unit     "trmnl-server"
   :port     8080
   :unit-src "deploy/trmnl-server.service"})

(let [{:keys [label dir unit port]} target]
  (println (str "Target: " label " (~/" dir ", port " port ", unit " unit ")")))

(def remote-dir (str "~/" (:dir target)))

(println "Build uber jar")
(shell "clojure" "-T:build" "uber")

;; Harmless on an existing install, and what makes a first deploy to a fresh Pi work at all.
(shell "ssh" host (str "mkdir -p " remote-dir))

(println "Copy jar")
(shell "scp" jar-path (str host ":" remote-dir "/trmnl-server.jar"))

(defn remote-registry? []
  (zero? (:exit (shell {:continue true}
                  "ssh" host (str "test -f " remote-dir "/devices.edn")))))

(if push-devices?
  (do
    (when-not (fs/exists? devices-path)
      (println (str "No " devices-path " to push")) (System/exit 1))
    ;; The remote registry is the authoritative one — displays are registered and edited
    ;; through the web pages, which write that file, and their tokens are generated there.
    ;; Pushing over it unregisters every display added since the local copy was made, and
    ;; the tokens can't be recovered from this end. So --devices is now for seeding a
    ;; target that hasn't got one.
    (when (and (remote-registry?) (not force?))
      (println (str "Refusing --devices: " host ":" remote-dir "/devices.edn already exists."))
      (println "      That file is the one the web pages write, so it may hold displays")
      (println "      (and tokens) that only exist there. Copy it here first, or pass")
      (println "      --force to overwrite it.")
      (System/exit 1))
    (println "Copy device registry")
    (shell "scp" devices-path (str host ":" remote-dir "/devices.edn")))
  ;; Not pushing: say so when the target has no registry at all. The server copes — a
  ;; display that polls provisions itself and waits on / to be configured — but none of
  ;; them gets a forecast until somebody does, which is expected on a fresh Pi and a
  ;; problem anywhere else.
  (when-not (remote-registry?)
    (println "NOTE: no devices.edn on" host (str remote-dir " — no display is configured, so"))
    (println "      each one that polls will show its setup screen until it's configured from / .")))

;; Same shape as the devices.edn note above, and for the same reason: the Cloudflare Access
;; settings live only on the Pi (deploy never ships them), so the only thing this end can
;; usefully do is notice when the target hasn't got them.
(when-not (zero? (:exit (shell {:continue true}
                          "ssh" host (str "test -f " remote-dir "/access.env"))))
  (println "NOTE: no access.env on" host (str remote-dir " — / and every /devices/ page will"))
  (println "      be open to anyone who can reach the server, including the forms that")
  (println "      configure and edit displays. See deploy/access.env.example."))

(println "Copy service file")
(shell "scp" (:unit-src target) (str host ":~/" (:unit target) ".service"))
(shell "ssh" host (str "sudo mv ~/" (:unit target) ".service"
                    " /etc/systemd/system/" (:unit target) ".service"
                    " && sudo systemctl daemon-reload"
                    " && sudo systemctl enable " (:unit target)))

(println (str "Restart " (:unit target)))
(shell "ssh" host (str "sudo systemctl restart " (:unit target)))

;; /health rather than /api/display: the device API now resolves the caller's ID header
;; against the registry and 404s an unknown device, so a bare curl is no longer a
;; liveness signal.
(defn healthy? []
  (->> (shell {:continue true}
         "ssh" host (str "curl -sf -o /dev/null http://localhost:" (:port target) "/health"))
    :exit
    zero?))

(println "Waiting for server to come back up...")
(loop [attempts-left 20]
  (cond
    (healthy?) (println (str "Deployed and healthy (" (:label target) ")."))
    (pos? attempts-left) (do (Thread/sleep 1000)
                           (recur (dec attempts-left)))
    :else (do (println "Server did not become healthy within 40s of restart")
            (System/exit 1))))

(ns boostbox.version
  "One name for every HTTP request this repo sends (workspace rule 17).

   Hosts read user agents: the Podcast Index refuses a generic one with a 403
   that reads like an auth failure, Mastodon admins read them to judge a bot,
   and a podcast host may block a library default. So every request -- the
   Podcast Index, Mastodon, feeds, boost links, banner art, BoostBox itself and
   the MSP ingest -- carries this one string. Relay WebSockets do not: on
   2026-11-29 relay.damus.io refused a WebSocket that sent a User-Agent."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]))

(def version
  "From resources/boostbox/VERSION, which every build carries. Raise it with a
   release that changes behaviour."
  (or (some-> (io/resource "boostbox/VERSION") slurp str/trim not-empty)
      "0.0.0"))

(def user-agent
  (str "Boostr_Bot/" version " (+https://tardbox.com)"))

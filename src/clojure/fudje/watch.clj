(ns fudje.watch
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.file ClosedWatchServiceException FileSystems Files FileVisitResult
                          LinkOption Path SimpleFileVisitor StandardWatchEventKinds
                          WatchEvent WatchEvent$Kind WatchService]
           [java.util.concurrent Executors TimeUnit]))

(def kind->event
  {StandardWatchEventKinds/ENTRY_CREATE :create
   StandardWatchEventKinds/ENTRY_MODIFY :modify
   StandardWatchEventKinds/ENTRY_DELETE :delete
   StandardWatchEventKinds/OVERFLOW     :overflow})

(def ^:private no-follow
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(defn- relevant? [^Path path]
  (let [filename (.getFileName path)]
    (or (str/ends-with? filename ".clj")
        (str/ends-with? filename ".cljc"))))

(let [event-kinds (into-array WatchEvent$Kind
                              [StandardWatchEventKinds/ENTRY_CREATE
                               StandardWatchEventKinds/ENTRY_MODIFY
                               StandardWatchEventKinds/ENTRY_DELETE])]
  (defn- register-tree!
    ([root ^WatchService watch-service key->dir]
     (register-tree! root watch-service key->dir nil))
    ([^Path root ^WatchService watch-service key->dir on-file]
     (Files/walkFileTree
       root
       (proxy [SimpleFileVisitor] []
         (preVisitDirectory [^Path dir _attrs]
           (let [watch-key (.register dir watch-service event-kinds)]
             (swap! key->dir assoc watch-key dir))
           FileVisitResult/CONTINUE)
         (visitFile [^Path file _attrs]
           (when (and on-file (relevant? file))
             (on-file file))
           FileVisitResult/CONTINUE)
         (visitFileFailed [_file _exc]
           ;; Prevents walkFileTree from aborting if a temp file disappears mid-walk
           FileVisitResult/CONTINUE)))))
  )

(defn- make-debouncer [on-events ^long debounce-ms]
  (let [scheduler (Executors/newSingleThreadScheduledExecutor)
        state     (atom {:pending {} :gen 0})
        flush!    (fn [expected-gen]
                    (let [new-state (swap! state
                                           (fn [{:keys [gen pending] :as s}]
                                             (if (= gen expected-gen)
                                               {:pending {}
                                                :flushed (vals pending)}
                                               (assoc s :flushed nil))))]
                      (try
                        (some-> (:flushed new-state)
                                on-events)
                        (catch Exception e
                          (println e)))))]
    {:push! (fn [event]
              (let [{:keys [gen]} (swap! state
                                         (fn [{:keys [pending gen]}]
                                           {:pending (assoc pending (:path event) event)
                                            :gen     (inc (or gen 0))}))]
                (.schedule scheduler
                           ^Runnable (partial flush! gen)
                           debounce-ms
                           TimeUnit/MILLISECONDS)))
     :stop! (fn [] (.shutdownNow scheduler))}))

(defn start!
  "Recursively watches `dir-path` for `.clj` file changes and calls `on-events`
   with a seq of deduplicated event maps after `debounce-ms` of quiet time."
  ([dir-path on-events]
   (start! dir-path on-events 150))
  ([dir-path on-events debounce-ms]
   (let [watcher   (.newWatchService (FileSystems/getDefault))
         root-file (io/file dir-path)
         root-path (if (.exists root-file)
                     (.toPath root-file)
                     (throw
                       (IllegalArgumentException. "Directory doesn't exist!")))
         key->dir  (atom {})
         {:keys [push! stop!]} (make-debouncer on-events debounce-ms)]
     (register-tree! root-path watcher key->dir)
     (let [worker (future
                    (try
                      (while (not (.isInterrupted (Thread/currentThread)))
                        (when-let [watch-key (.take watcher)] ;; blocks
                          (when-let [^Path dir (get @key->dir watch-key)]
                            (doseq [^WatchEvent event (.pollEvents watch-key)
                                    :let [kind (.kind event)]]
                              (if (= kind StandardWatchEventKinds/OVERFLOW)
                                (push! {:type :overflow
                                        :path (str dir)})
                                (let [full-path (.resolve dir ^Path (.context event))
                                      ev-type   (get kind->event kind :unknown)]
                                  ;; register new subdirectory trees so nested .clj files are caught
                                  (when (and (= ev-type :create)
                                             (Files/isDirectory full-path no-follow))
                                    (try
                                      (register-tree! full-path watcher key->dir
                                                      #(push! {:type :create :path (str %)}))
                                      (catch Exception _
                                        (println "Failed to register new directory:" full-path))))
                                  ;; Only emit events for .clj files
                                  (when (relevant? full-path)
                                    (push! {:type ev-type
                                            :path (str full-path)}))))))
                          (when-not (.reset watch-key)
                            (swap! key->dir dissoc watch-key))))
                      (catch ClosedWatchServiceException _
                        (println "Watcher for" dir-path "was closed!"))
                      (catch InterruptedException _
                        (println "Watcher thread was interrupted."))))]
       (fn [] ;; stop-fn
         (.close watcher)
         (future-cancel worker)
         (stop!))))))

(comment
  (def stop-watch
    (start! "src/clojure"
            (fn [events] (doseq [e events] (prn e)))
            200))

  (stop-watch)

  )



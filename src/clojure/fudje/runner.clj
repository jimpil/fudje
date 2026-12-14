(ns fudje.runner
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.spec.alpha :as s]
            [clojure.test :as t]
            [clojure.tools.namespace.dir :as tns-dir]
            [clojure.tools.namespace.track :as tns-track]
            [fudje.watch :as watch])
  (:gen-class)
  (:import [java.io PushbackReader]))

(def default-focus-keys #{:focus})
(def default-skip-keys #{:skip})
(def fail-fast-types  #{:error :fail})
(def default-test-paths ["test"])
(def has-test-meta?   (comp :test meta))
(defn absolute-file [s] (-> s io/file .getAbsoluteFile))

(defn- in-meta? [ks obj]
  (->> obj meta keys (some (partial contains? ks))))

(defn- filter-namespaces [key-set syms]
  (filter
    (comp
      (partial in-meta? key-set)
      find-ns)
    syms))

(defn- focused-vars [focus-set]
  (->> (all-ns)
       (mapcat (comp vals ns-publics))
       (filter (comp focus-set meta))))

(defn- strip-ns!
  [ns-sym {:fudje.runner/keys [focus-meta skip-meta var-focus var-skip]
           :or {focus-meta default-focus-keys
                skip-meta  default-skip-keys}}]
  (let [test-vars  (->> ns-sym
                        ns-publics
                        vals
                        (filter has-test-meta?))
        focus-vars (or (some->> (not-empty var-focus)
                                (keep resolve))
                       (filter (partial in-meta? focus-meta) test-vars))
        skip-vars  (if (seq focus-vars)
                     (remove (set focus-vars) test-vars)
                     (or (some->> (not-empty var-skip)
                                  (keep resolve))
                         (filter (partial in-meta? skip-meta) test-vars)))]
    (doseq [sv skip-vars]
      (println "-Skipping Var:" sv)
      (->> sv
           meta
           :name
           symbol
           (ns-unmap ns-sym)))))

(def current-context (volatile! []))
(def var-timings (volatile! {}))
(def ns-timings (volatile! {}))

(defn- print-new-contexts! []
  (let [new-ctx  (vec (reverse t/*testing-contexts*))
        prev-ctx @current-context]
    (when (not= new-ctx prev-ctx)
      ;; Find how many outer levels haven't changed
      (let [common-depth (count (take-while true? (map = prev-ctx new-ctx)))]
        (vreset! current-context new-ctx)
        (t/with-test-out
          (doseq [^long depth (range common-depth (count new-ctx))
                  :let [indent (.repeat "  " (unchecked-inc depth))]]
            (println (.concat indent (nth new-ctx depth)))))))))

(defmethod t/report :begin-test-ns
  [{:keys [ns]}]
  (let [ns-str (name (ns-name ns))]
    (t/with-test-out
      (println)
      (println ns-str))
    (vswap! ns-timings assoc-in [ns-str :start] (System/nanoTime))))

(defmethod t/report :end-test-ns
  [{:keys [ns]}]
  (let [ns-str (name (ns-name ns))]
    (vswap! ns-timings assoc-in [ns-str :end] (System/nanoTime))))

(defmethod t/report :begin-test-var
  [{:keys [var]}]
  (let [var-meta (meta var)]
    (t/with-test-out
      (println \space (:name var-meta)))
    (vswap! current-context empty)
    (vswap! var-timings assoc-in [var :start] (System/nanoTime))))

(defmethod t/report :end-test-var
  [{:keys [var]}]
  (vswap! var-timings assoc-in [var :end] (System/nanoTime)))

(defmethod t/report :pass
  [_]
  (t/inc-report-counter :pass)
  (print-new-contexts!))

(def ^:dynamic  *fail-fast?* false)
(defonce default-fail  (get-method t/report :fail))
(defonce default-error (get-method t/report :error))

(defmethod t/report :error
  [m]
  (print-new-contexts!)
  (default-error m)
  (and *fail-fast?*
       (contains? fail-fast-types :error)
       (System/exit -1)))

(defmethod t/report :fail
  [m]
  (print-new-contexts!)
  (default-fail m)
  (and *fail-fast?*
       (contains? fail-fast-types :fail)
       (System/exit -1)))

(defn- run-tests
  "Essentially a wrapper around `clojure.test/run-tests`,
   which respects all the supported options."
  [{::keys [focus-meta skip-meta paths fail-fast? ns-focus ns-skip var-focus var-skip watching?]
    :or {paths      default-test-paths
         focus-meta default-focus-keys
         skip-meta  default-skip-keys}
    :as opts}]
  (let [roots  (map absolute-file paths)
        ;; Scan the directories and build a dependency tracking map
        tracker (-> (tns-track/tracker)
                    (tns-dir/scan-dirs roots))
        ;; Extract the namespaces in correct topological order
        all-nss  (get tracker ::tns-track/load)
        require! (cond-> #(require % :reload)
                         watching?
                         ;; destroys the old Namespace object, otherwise the watcher
                         ;; won't detect metadata changes (e.g. :focus/:skip)
                         (comp #(doto % remove-ns)))
        _ (doseq [n all-nss] (require! n))
        ns-focus (or (some->> (not-empty var-focus)
                              (map (comp symbol namespace)))
                     (not-empty ns-focus)
                     (seq (filter-namespaces focus-meta all-nss))
                     (map #(-> % meta :ns ns-name symbol)
                          (focused-vars focus-meta)))
        ns-skip  (when (empty? ns-focus)
                   (or (some->> (not-empty var-skip)
                                (map (comp symbol namespace)))
                       (not-empty ns-skip)
                       (filter-namespaces skip-meta all-nss)))
        nss  (cond->> all-nss
                      (seq ns-focus)
                      (keep (let [ns-focus (set ns-focus)]
                              #(or (ns-focus %)
                                   (println "Skipping Namespace:" %))))

                      (seq ns-skip)
                      (keep (let [ns-skip (set ns-skip)]
                              #(if (not (contains? ns-skip %))
                                 %
                                 (println "Skipping Namespace:" %))))
                      true doall)]
    (doseq [n nss] (strip-ns! n opts))
    (if fail-fast?
      (binding [*fail-fast?* true]
        (apply t/run-tests nss))
      (apply t/run-tests nss))))

;;;;;;
(s/def ::paths       (s/coll-of string? :kind vector?))
(s/def ::watch-paths (s/coll-of string? :kind vector?))
(s/def ::fail-fast? boolean?)
(s/def ::focus-meta (s/coll-of keyword? :kind set?))
(s/def ::skip-meta  (s/coll-of keyword? :kind set?))
(s/def ::ns-focus   (s/coll-of symbol?  :kind set?))
(s/def ::ns-skip    (s/coll-of symbol?  :kind set?))
(s/def ::var-focus  (s/coll-of qualified-symbol? :kind set?))
(s/def ::var-skip   (s/coll-of qualified-symbol? :kind set?))

(s/def ::config
  (s/keys :req []
          :opt [::paths
                ::fail-fast?
                ::focus-meta
                ::skip-meta
                ::ns-focus
                ::ns-skip
                ::var-focus
                ::var-skip
                ::watch-paths]))

(defn read-config [^String s]
  (when-some [f (some-> s io/file)]
    (when (.exists f)
      (with-open [rdr (PushbackReader. (io/reader f))]
        (edn/read rdr)))))

(defn- timing*
  [{:keys [^long start ^long end]}]
  (unchecked-subtract end start))

(defn print-slowest
  [n]
  (let [slow-nss  (->> (update-vals @ns-timings timing*) (sort-by val >) (take n))
        slow-vars (->> (update-vals @var-timings timing*) (sort-by val >) (take n))]
    (when (seq slow-nss)
      (println)
      (println "Top" (count slow-nss) "slowest Namespaces:")
      (doseq [[ns-str nanos] slow-nss]
        (println ns-str \- (float (/ nanos 1000000)) "ms"))
      (when (seq slow-vars)
        (println)
        (println "Top" (count slow-vars) "slowest Vars:")
        (doseq [[v nanos] slow-vars]
          (println v \- (float (/ nanos 1000000)) "ms"))))))

(defn -main [& args]
  (let [options (or (read-config (first args))
                    (read-config "tests.edn")
                    (read-config "fudje.edn")
                    (println "No config file-path provided, and no 'tests.edn or 'fudje.edn' found - proceeding with default options...")
                    {})]
    ;; validate config
    (if-some [errors (s/explain-data ::config options)]
      (throw (ex-info "Invalid config!" errors))
      (if-some [watch-paths (not-empty (::watch-paths options))]
        ;; watcher code-path
        (let [options (assoc options ::watching? true)
              done     (promise)
              stop-fns (doall
                         (for [wp watch-paths]
                           (watch/start! wp
                                         (fn [events]
                                            ;; (doseq [e events] (prn e))
                                           (run-tests options))
                                         1000)))]
          (-> (Runtime/getRuntime)
              (.addShutdownHook
                (Thread. ^Runnable (fn []
                                     (println "\nStopping watcher(s)...")
                                     (doseq [stop stop-fns] (stop))
                                     (deliver done true)))))
          (println "Watching" (pr-str watch-paths) "for .clj/.cljc changes.")
          (println "Press Ctrl+C to exit.")
          @done
          (shutdown-agents))
        ;; typical runner path
        (let [options (assoc options ::watching? false)
              {:keys [fail error]} (time (run-tests options))]
          (print-slowest 5)
          (shutdown-agents)
          (when (or (pos? fail)
                    (pos? error))
            (System/exit -1)))))))
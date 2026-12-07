(ns fudje.runner
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.spec.alpha :as s]
            [clojure.test :as t]
            [clojure.tools.namespace.dir :as tns-dir]
            [clojure.tools.namespace.track :as tns-track])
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

(defmethod t/report :begin-test-ns
  [{:keys [ns]}]
  (t/with-test-out
    (println (str ns))))

(defmethod t/report :begin-test-var
  [{:keys [var]}]
  (let [var-meta (meta var)]
    (t/with-test-out
      (println \space (:name var-meta)))))

(defonce print-current-context
  (memoize (fn [_ ctx] (println "   " ctx))))

(defmethod t/report :pass
  [_]
  (when-some [ctx (first t/*testing-contexts*)]
    (t/with-test-out
      (print-current-context (first t/*testing-vars*) ctx))))

(defn- run-tests
  "Essentially a wrapper around `clojure.test/run-tests`,
   which respects all the supported options."
  [{::keys [focus-meta skip-meta paths fail-fast? ns-focus ns-skip var-focus var-skip]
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
        _ (doseq [n all-nss] (require n :reload))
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
      (let [orig-report clojure.test/report]
        (binding [t/report (fn [{:keys [type] :as rep}]
                                 (orig-report rep)
                                 (when (contains? fail-fast-types type)
                                   (System/exit -1)))]
          (apply t/run-tests nss)))
      (apply t/run-tests nss))))

;;;;;;
(s/def ::paths      (s/coll-of string? :kind vector?))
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
                ::var-skip]))

(defn read-config [^String s]
  (when-some [f (some-> s io/file)]
    (when (.exists f)
      (with-open [rdr (PushbackReader. (io/reader f))]
        (edn/read rdr)))))

(defn -main [& args]
  (let [options (or (read-config (first args))
                    (read-config "tests.edn")
                    (read-config "fudje.edn")
                    (println "No config file-path provided, and no 'tests.edn or 'fudje.edn' found - proceeding with default options...")
                    {})]
    ;; validate config
    (if-some [errors (s/explain-data ::config options)]
      (throw (ex-info "Invalid config!" errors))
      (let [{:keys [fail error]} (time (run-tests options))]
        (when (or (pos? fail)
                  (pos? error))
          (System/exit -1))))))
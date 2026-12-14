(ns hive-hot.core
  "Hot-reload registry built on clj-reload.

   Extends tonsky/clj-reload with:
   - Named component registry
   - Event-driven listeners (for hive-events integration)
   - Status tracking and introspection
   - Cascade control
   - Watcher integration with coordinated debouncing
   - Scoped reload: load the changes under a set of source roots, drag in
     their dependents, DECLINE every other change — with a per-file baseline
     so a declined change stays pending for the reload that owns it
     (clj-reload keeps one scalar :since for the whole image)

   Design: Composition over reimplementation."
  (:require [hive-hot.diagnostic :as diagnostic]
            [clj-reload.core :as reload]
            [clj-reload.parse :as parse]
            [clojure.java.io :as io]
            [hive-hot.events :as events]
            [hive-hot.dirs :as dirs]
            [hive-hot.protocols :as protocols]
            [hive-hot.pinned :as pinned]
            [hive-hot.plan :as plan])
  (:import [java.io File]))

;; =============================================================================
;; Registry
;; =============================================================================

;; Registry of hot-reloadable components.
;;
;; Structure:
;; {component-id {:ns symbol
;;                :on-reload fn
;;                :on-error fn
;;                :status :idle|:reloading|:error
;;                :last-reload instant}}
(defonce ^:private registry (atom {}))

;; Reload event listeners.
;;
;; Structure:
;; {listener-id (fn [event] ...)}
(defonce ^:private listeners (atom {}))

;; Track if clj-reload has been initialized.
(defonce ^:private initialized? (atom false))

;; Per-file baseline: {File -> mtime this registry last LOADED it at}.
;; clj-reload keeps one scalar :since for the whole image, so a change one
;; reload declined would vanish from the next reload's view; this map is what
;; keeps a declined change pending for the reload that owns its root.
(defonce ^:private seen (atom {}))

;; The change baseline for a file this registry has no per-file entry for: the
;; :since the registry was initialized with (the JVM start time when the host
;; passes it). clj-reload's own :since advances with every pass, including a pass
;; that never went through this registry, and a file that moved on disk after the
;; image loaded it (a fast-forward) would vanish from the plan once :since moved
;; past it. nil until init!/adoption; then the plan falls back to :since.
(defonce ^:private floor (atom nil))

;; Canonical paths of the dirs the INITIAL init declared (init!, or the
;; classpath dirs an adopted clj-reload came up with). remove-dirs! never
;; releases one of these: they are the host's own source, not a plugged-in root.
(defonce ^:private core-dirs (atom #{}))

;; {canonical-dir #{owner ...}}: who asked for a dir through extend-init!
;; (see hive-hot.dirs). remove-dirs! only drops a dir no OTHER owner claims.
(defonce ^:private dir-claims (atom {}))
;; {canonical-path #{owner ...}}: EMIT-ONLY watch paths (dirs or single files)
;; claimed through add-watch-dirs!. The watcher reports :file/changed for them;
;; clj-reload never tracks them. Kept apart from dir-claims on purpose: what a
;; consumer wants to HEAR about is not what the image should RELOAD.
(defonce ^:private watch-claims (atom {}))

(defn watch-set
  "The paths a watcher must register: the reload `dirs` followed by the
   emit-only `extra` paths, each once by canonical path, the first spelling
   winning. Pure. With no extras it is exactly `dirs`, which is what keeps the
   default watcher's behaviour unchanged."
  [dirs extra]
  (let [canon (fn [p] (.getCanonicalPath (io/file p)))]
    (first
     (reduce (fn [[out seen] p]
               (let [c (canon p)]
                 (if (seen c) [out seen] [(conj out p) (conj seen c)])))
             [[] #{}]
             (concat dirs extra)))))


(defn- clj-var
  "A clj-reload var by name, private or not — find-var skips the compiler's
   privacy check. hive-hot pins clj-reload 1.0.0; throws when an internal moved."
  [sym]
  (or (find-var sym)
      (throw (ex-info (str "clj-reload internal not found: " sym) {:var sym}))))

(defn- reload-config
  "clj-reload's live config map, or nil before any init."
  []
  (let [v (clj-var 'clj-reload.core/*config*)]
    (when (bound? v) @v)))

(defn- state-atom [] @(clj-var 'clj-reload.core/*state))

(defn- reload-state [] @(state-atom))

(defn- canonical ^String [f] (.getCanonicalPath (io/file f)))

(defn- under-root?
  [^String root ^String path]
  (or (= root path) (.startsWith path (str root File/separator))))

(defn- tracked-files
  "Every source file clj-reload tracks: the files under its :dirs whose name
   matches its :files pattern — the same enumeration its own scan makes, keyed
   by the same relative File objects."
  []
  (let [{:keys [dirs files]} (reload-config)
        pattern (or files #".*\.cljc?")]
    (into []
          (comp (mapcat #(file-seq (io/file %)))
                (filter #(.isFile ^File %))
                (filter #(re-matches pattern (.getName ^File %))))
          dirs)))

(defn- file-namespaces
  "Namespaces `f` defines: from clj-reload's state when it knows the file, else
   by parsing it. An unparsable file defines nothing here — the reload itself
   reports it."
  [state ^File f]
  (or (get-in state [:files f :namespaces])
      (let [parsed (parse/read-file f)]
        (when (map? parsed) (set (keys parsed))))))

;; =============================================================================
;; Initialization
;; =============================================================================

(declare init!)

(defn- record-core-dirs!
  "Remember clj-reload's CURRENT dirs as the core ones remove-dirs! keeps."
  []
  (reset! core-dirs (into #{} (map canonical) (:dirs (reload-config)))))

(defn- ensure-initialized!
  "Make a reload possible on a registry nobody initialized. clj-reload
   initializes itself at load with every classpath dir; when that config is
   present it is ADOPTED — resetting it to [\"src\"] would silently drop the
   dirs a REPL user expects to be watched. Only a bare clj-reload gets `init!`."
  []
  (when-not @initialized?
    (if (seq (:dirs (reload-config)))
      (do (reset! seen {})
          (reset! floor (:since (reload-state)))
          (record-core-dirs!)
          (reset! initialized? true))
      (init!))))

(defn init!
  "Initialize hive-hot with source directories.

   Options (passed to clj-reload/init):
   - :dirs      - Source directories (default: [\"src\"])
   - :no-reload - Namespaces to never reload
   - :no-unload - Namespaces to reload but not unload
   - :since     - Epoch ms the change baseline starts from (default: now). A
                  file modified after it counts as changed on the first reload;
                  pass the JVM start time so edits made before this init are
                  not silently taken as the baseline.

   Resets the per-file baseline. The dirs this call declares are the CORE dirs:
   `remove-dirs!` never releases them. Use `ensure-init!` to extend an
   initialized registry without resetting it.

   Example:
   ```clojure
   (init! {:dirs [\"src\" \"dev\"]
           :no-reload '#{user}})
   ```"
  ([] (init! {:dirs ["src"]}))
  ([opts]
   (reload/init (dissoc opts :since))
   (when-let [since (:since opts)]
     (swap! (state-atom) assoc :since (long since)))
   (reset! seen {})
   (reset! floor (:since (reload-state)))
   (reset! dir-claims {})
   (record-core-dirs!)
   (reset! initialized? true)
   :initialized))

;; =============================================================================
;; Listener API
;; =============================================================================

(defn add-listener!
  "Add a reload event listener.

   Events:
   - {:type :reload-start}
   - {:type :reload-success :unloaded [...] :loaded [...] :ms elapsed}
   - {:type :reload-error :failed ns :error ex}
   - {:type :component-callback :component id :callback :on-reload|:on-error}"
  [listener-id listener-fn]
  (swap! listeners assoc listener-id listener-fn))

(defn remove-listener!
  "Remove a reload event listener."
  [listener-id]
  (swap! listeners dissoc listener-id))

(defn- notify! [event]
  (doseq [[_id listener-fn] @listeners]
    (try
      (listener-fn event)
      (catch Exception e
        (println "[hive-hot] Listener error:" (.getMessage e))))))

;; =============================================================================
;; Component API
;; =============================================================================

(defn reg-hot
  "Register a component for hot-reload callbacks.

   Options:
   - :ns        - Namespace symbol (required)
   - :on-reload - Callback after successful reload (fn [])
   - :on-error  - Callback on reload failure (fn [exception])

   Note: clj-reload handles dependency tracking automatically.
   Use this for application-level callbacks (restart server, etc).

   Example:
   ```clojure
   (reg-hot :http-server
     {:ns 'my.server
      :on-reload #(println \"Server code reloaded!\")})
   ```"
  [component-id {:keys [ns on-reload on-error] :as opts}]
  {:pre [(keyword? component-id) (symbol? ns)]}
  (swap! registry assoc component-id
         {:ns ns
          :on-reload (or on-reload (fn []))
          :on-error (or on-error (fn [_]))
          :status :idle
          :last-reload nil})
  component-id)

(defn unreg-hot
  "Unregister a component."
  [component-id]
  (swap! registry dissoc component-id)
  nil)

(defn get-component
  "Get component registration by ID."
  [component-id]
  (get @registry component-id))

(defn list-components
  "List all registered component IDs."
  []
  (keys @registry))

;; =============================================================================
;; Core Reload
;; =============================================================================

(defn- run-component-callbacks!
  "Run callbacks for components whose namespaces were reloaded."
  [result]
  (let [{:keys [loaded failed exception]} result
        loaded-set (set loaded)]
    (doseq [[id {:keys [ns on-reload on-error]}] @registry]
      (cond
        ;; Namespace failed to load
        (= ns failed)
        (do
          (swap! registry assoc-in [id :status] :error)
          (notify! {:type :component-callback :component id :callback :on-error})
          (when on-error (on-error exception)))

        ;; Namespace was reloaded successfully
        (contains? loaded-set ns)
        (do
          (swap! registry update id merge
                 {:status :idle
                  :last-reload (java.time.Instant/now)})
          (notify! {:type :component-callback :component id :callback :on-reload})
          (when on-reload (on-reload)))))))

(defn- since-floor
  "The baseline for a loaded file with no per-file entry: the registry's init
   floor, never later than clj-reload's own :since (`old-since`)."
  [old-since]
  (if-let [fl @floor] (min fl old-since) old-since))

(defn scope-plan
  "What a scoped reload of `roots` WOULD do — no effects.

   Compares every tracked file's mtime against this registry's per-file
   baseline (falling back to clj-reload's :since), splits the changed files by
   root, and closes the wanted namespaces forward over the current require
   graph. `roots` nil or empty means every tracked dir.

   opts:
     :force?  treat EVERY tracked file under the roots as changed, whatever its
              mtime. The image can diverge from disk without any file moving
              (a load-file from another checkout, a REPL redefinition), and an
              mtime scan cannot see that; a forced plan re-reads the roots so the
              image matches the source they hold again. Dependents still
              cascade and :no-reload still masks.

   Returns
     {:roots     [canonical root ...]   nil when unscoped
      :want      [File ...]             changed under the roots — loaded
      :dragged   [File ...]             changed outside, but a dependent of a
                                        wanted namespace — loaded, since the
                                        cascade must recompile it anyway
      :skipped   [File ...]             changed outside, unrelated — DECLINED;
                                        stays pending for its own root
      :cascade   [ns ...]              tracked require-graph closure, INCLUDING
                                        unchanged dependents; potential namespace
                                        reloads, before live/no-reload filtering.
                                        Untracked namespaces are not covered.
      :mask      #{ns ...}              namespaces pinned :no-reload for the run,
                                        including the :pinned protocol definers
      :withheld  #{ns ...}              work clj-reload holds QUEUED (from an
                                        earlier, failed or unscoped pass) for
                                        namespaces outside the roots and the
                                        cascade — taken out of the pass and
                                        put back after it
      :queued    [ns ...]               queued work the pass does run
      :definers  {ns #{ns ...}}         protocol/interface definers in the
                                        cascade the pass reloads, each with the
                                        live namespaces that MUST be reloaded
                                        after it (implementors and direct
                                        dependents; see hive-hot.protocols)
      :pinned    {ns {:reason kw :implementors [ns ...]}}
                                        protocol definers in the cascade NOT
                                        reloaded in place: outside the roots, or
                                        implemented by a namespace no reload can
                                        reach
      :since     long | nil             the :since window the run needs, nil
                                        when there is nothing to load
      :old-since long
      :forced?   bool}"
  ([roots] (scope-plan roots {}))
  ([roots {:keys [force?]}]
   (let [state     (reload-state)
         old-since (:since state 0)
         roots*    (some->> (seq roots) (mapv canonical))
         mtime     (fn [^File f] (.lastModified f))
         all       (tracked-files)
         live-libs @@(clj-var 'clojure.core/*loaded-libs*)
         ;; A file this registry never loaded has no baseline of its own. When
         ;; one of its namespaces is live, the image holds a version of it that
         ;; is at least as old as the floor, so a later mtime is a change even
         ;; if clj-reload's :since has moved past it. A file the image never
         ;; required has no version to be stale about: it keeps :since.
         baseline  (fn [f] (or (get @seen f)
                               (if (some live-libs (file-namespaces state f))
                                 (since-floor old-since)
                                 old-since)))
         in-roots? (if roots*
                     (fn [f] (let [p (canonical f)]
                               (boolean (some #(under-root? % p) roots*))))
                     (constantly true))
         changed   (filterv #(or (and force? (in-roots? %))
                                 (> (mtime %) (baseline %)))
                            all)
         {want true outside false} (group-by in-roots? changed)
         want      (vec want)
         nses-of   (fn [f] (or (file-namespaces state f) #{}))
         want-nses (into #{} (mapcat nses-of) want)
         deps      (plan/dependees (plan/graph->sources (:namespaces state)))
         closure   (plan/dependents-closure deps want-nses)
         {dragged true skipped false} (group-by (fn [f] (boolean (some closure (nses-of f))))
                                                outside)
         dragged   (vec dragged)
         admitted  (into (set want) dragged)
         window    (when (seq admitted)
                     (dec (transduce (map mtime) min Long/MAX_VALUE admitted)))
         ;; run-clj-reload! scans from the EARLIER of the old baseline and
         ;; the admitted window. Mask that same interval, including unrelated
         ;; edits saved before the requested files.
         scan-since (when window (min old-since window))
         exposed   (when scan-since (filter #(> (mtime %) scan-since) all))
         mask      (into #{}
                         (comp (remove admitted) (mapcat nses-of) (remove closure))
                         exposed)
         ;; The protocol interlock: which definers in the cascade the pass
         ;; reloads (and who must follow each), which it must leave in place.
         ns-files  (fn [ns] (get-in state [:namespaces ns :ns-files]))
         no-reload (into (set (:no-reload (reload-config))) mask)
         interlock (when (seq closure)
                     (protocols/analyze
                       {:candidates (remove no-reload closure)
                        :deps       deps
                        :tracked?   #(contains? (:namespaces state) %)
                        :no-reload  no-reload
                        :in-roots?  (if roots*
                                      #(boolean (some in-roots? (ns-files %)))
                                      (constantly true))}))
         pinned    (:pinned interlock {})
         mask      (into mask (keys pinned))
         ;; Work an earlier pass left queued in clj-reload (a failed load is
         ;; consed back onto :to-unload, the rest of :to-load stays) is replayed
         ;; by the next pass whoever runs it. Attribute it by file: a queued
         ;; namespace outside the roots and the cascade is WITHHELD.
         queued    (distinct (concat (:to-unload state) (:to-load state)))
         foreign?  (fn [ns]
                     (let [files (ns-files ns)]
                       (boolean
                         (and roots* (seq files) (not (closure ns))
                              (not-any? in-roots? files)))))
         withheld  (into (set (filter foreign? queued))
                         (filter pinned) queued)]
     {:roots roots* :want want :dragged dragged :skipped (vec skipped)
      :cascade (vec (sort closure))
      :mask mask :since window :old-since old-since
      :withheld withheld
      :queued (vec (remove withheld queued))
      :definers (:definers interlock {})
      :pinned pinned
      :forced? (boolean force?)})))

(defn- live-ns?
  "Whether `ns-obj` is still the Namespace object the image resolves its name to."
  [ns-obj]
  (identical? ns-obj (find-ns (ns-name ns-obj))))

(defn- unalias-stale!
  "Drop every alias, in every live namespace, whose target Namespace object is
   no longer the one the image resolves that name to - typically one the pass
   just removed. A namespace that keeps such an alias fails its next ns form
   with 'Alias x already exists'. Returns the dropped aliases as
   [{:holder ns :alias sym :target sym} ...]."
  []
  (vec (for [holder (all-ns)
             [a target] (ns-aliases holder)
             :when (not (live-ns? target))]
         (do (ns-unalias holder a)
             {:holder (ns-name holder) :alias a :target (ns-name target)}))))

(defn- realias!
  "After the load half of a pass: put back each alias `unalias-stale!` dropped.
   A holder whose own load re-created it is reported :reloaded; one the pass
   did not load is pointed at the live target and reported :realiased; when no
   namespace by that name exists any more the alias stays dropped, :unaliased."
  [dropped]
  (mapv (fn [{:keys [holder alias target]}]
          (let [h       (find-ns holder)
                current (some-> h ns-aliases (get alias))
                live    (find-ns target)
                action  (cond
                          (nil? h)                          :unaliased
                          (and current (live-ns? current))  :reloaded
                          live                              (do (.addAlias ^clojure.lang.Namespace h alias live)
                                                                :realiased)
                          :else                             :unaliased)]
            {:holder (str holder) :alias (str alias) :target (str target)
             :action action}))
        dropped))

(defn- clj-reload-pass!
  "One clj-reload pass with the alias trap disarmed: unload, drop every alias
   to a namespace object that is no longer live, load, then re-point what the
   load did not re-create. Holds clj-reload's lock across both halves. The
   result carries :aliases-repaired when any alias was touched."
  [opts]
  (.lock ^java.util.concurrent.locks.ReentrantLock reload/lock)
  (try
    (let [{:keys [unloaded]} (reload/unload opts)
          dropped            (unalias-stale!)
          result             (try
                               (reload/reload (dissoc opts :only))
                               (catch Throwable t
                                 (realias! dropped)
                                 (throw t)))]
      (cond-> (update result :unloaded #(into (vec unloaded) %))
        (seq dropped) (assoc :aliases-repaired (realias! dropped))))
    (finally
      (.unlock ^java.util.concurrent.locks.ReentrantLock reload/lock))))

(defn- run-clj-reload!
  "Drive one clj-reload pass for `plan`: lower :since to the plan's window and
   pin the plan's :mask as :no-reload for the duration, so the pass loads the
   admitted files (plus their dependents) and nothing else. Returns clj-reload's
   result map; a scan that throws — a wanted file that will not parse — is
   folded into {:failed sym :exception t} rather than escaping."
  [{:keys [mask since withheld]} clj-opts]
  (let [cfg-var (clj-var 'clj-reload.core/*config*)
        cfg     (reload-config)
        st      (state-atom)
        held    (update-vals (select-keys @st [:to-load :to-unload])
                             #(filterv (set withheld) %))]
    (when since
      (swap! st update :since #(min (or % since) since)))
    ;; Withheld queued work sits the pass out and is put back after it — even
    ;; when the pass throws — so its own root's reload still finds it.
    (when (seq withheld)
      (swap! st (fn [s] (-> s
                            (update :to-load #(vec (remove withheld %)))
                            (update :to-unload #(vec (remove withheld %)))))))
    (try
      (with-bindings {cfg-var (update cfg :no-reload (fnil into #{}) (concat mask withheld))}
        (clj-reload-pass! (merge {:throw false} clj-opts)))
      (catch Throwable t
        {:unloaded [] :loaded []
         :failed (or (:failed (ex-data t))
                     (some-> (:file (ex-data t)) str symbol)
                     'clj-reload.core/scan)
         :exception t})
      (finally
        (when (seq withheld)
          (swap! st (fn [s]
                      (-> s
                          (update :to-load #(vec (distinct (concat (:to-load held) %))))
                          (update :to-unload #(vec (distinct (concat (:to-unload held) %))))))))))))

(defn- stale-registrations
  "Handlers still registered from code this pass replaced.

   A registration captures a function VALUE: `(reg-fx :k handle-k)` puts the fn
   object in a registry that lives outside the namespace being reloaded. When
   the form that registers is guarded so it runs once, under a `defonce` or
   behind an `initialized?` flag, clj-reload preserves the guard, the namespace
   loads its new code, and the registry keeps invoking the old closure.

   Nothing else in this report can see that. The namespace appears in :loaded,
   its vars carry the new arglists, and the behaviour does not change. So the
   pass asks hive-events which of its registry entries no longer match the var
   they came from, restricted to the namespaces this pass actually reloaded.

   Soft-resolved on purpose: an older hive-events has no such scan, and a reload
   must not fail because its report could not be enriched. The vars are dropped
   from each row so the answer stays printable."
  [loaded]
  (when (seq loaded)
    (try
      (when-let [scan (requiring-resolve 'hive.events.staleness/stale-entries)]
        (seq (mapv #(select-keys % [:registry :id :owner])
                   (scan {:namespaces loaded}))))
      (catch Throwable _ nil))))

(defn- record-loaded!
  "Advance the per-file baseline after a pass. A file whose namespace loaded is
   now seen at the mtime clj-reload read it at; so is a file whose namespaces
   the image has never required (there is no version to be stale about); every
   other tracked file that had no explicit baseline keeps `old-since`, so the
   :since the pass advanced cannot hide a change it declined."
  [old-since loaded]
  (let [state  (reload-state)
        loaded (set loaded)
        live   @@(clj-var 'clojure.core/*loaded-libs*)]
    (swap! seen
           (fn [m]
             (reduce-kv (fn [m f {:keys [namespaces modified]}]
                          (cond
                            (and modified (some loaded namespaces))  (assoc m f modified)
                            (and modified (not-any? live namespaces)) (assoc m f modified)
                            (contains? m f)                          m
                            :else                                    (assoc m f (since-floor old-since))))
                        m
                        (:files state))))))

(defn- multi-file-namespaces
  "Loaded namespaces that clj-reload found in MORE THAN ONE file. Every file is
   loaded and the last one wins, so an edit to one can be shadowed by another —
   the silent \"reloaded, but the var did not change\" shape."
  [loaded]
  (let [state (reload-state)]
    (into {}
          (keep (fn [ns]
                  (let [files (get-in state [:namespaces ns :ns-files])]
                    (when (> (count files) 1)
                      [ns (mapv str files)]))))
          loaded)))

(defn- finish!
  "Common tail of every reload pass: component callbacks, listeners, events,
   and the result map hive-hot answers with.

   The result also carries :stale-registrations when the pass left a registry
   entry pointing at code it just replaced. That is the one failure this report
   could not otherwise show: loading succeeds, the namespace is listed, and the
   old closure keeps running. On failure it carries :root-cause, the innermost
   ex-cause, and :error names it after the wrapper message."
  [result start]
  (let [elapsed  (- (System/currentTimeMillis) start)
        success? (nil? (:failed result))
        stale    (stale-registrations (:loaded result))]
    (run-component-callbacks! result)
    (if success?
      (do (notify! {:type :reload-success
                    :unloaded (:unloaded result)
                    :loaded (:loaded result)
                    :ms elapsed})
          (events/emit-reload-success! (:loaded result) (:unloaded result) elapsed))
      (do (notify! {:type :reload-error
                    :failed (:failed result)
                    :error (:exception result)})
          (events/emit-reload-error! (:failed result) (:exception result))))
    (diagnostic/reload-outcome
      (cond-> (merge result {:success success? :ms elapsed})
      (:exception result) (diagnostic/with-root-cause)
      stale               (assoc :stale-registrations stale)))))

(defn- complete-protocol-cascade!
  "After a pass that reloaded protocol definers: reload every namespace that
   had to follow a definer but did not (see hive-hot.protocols/stale-followers)
   - an implementor clj-reload skipped because the require graph does not reach
   it or because it is missing from *loaded-libs*, or one it loaded BEFORE the
   definer. The followers are queued in clj-reload's own :to-unload / :to-load,
   in dependency order, and a further pass runs them under the same mask.
   Repeats while a follow-up pass leaves stale followers, at most 3 times.

   Returns `result` with the follow-up passes' :unloaded / :loaded appended and
   :protocol-cascade [{:definer ns :reloaded [ns ...]} ...]; a failing follow-up
   pass makes the result fail with its :failed / :exception."
  [result plan clj-opts]
  (loop [result result, n 0, cascade []]
    (let [stale (protocols/stale-followers (:definers plan) (:loaded result))]
      (if (or (empty? stale) (:failed result) (>= n 3))
        (cond-> result
          (seq cascade) (assoc :protocol-cascade cascade)
          (seq stale)   (assoc :protocol-stale
                               (into (sorted-map)
                                     (map (fn [[d s]] [(str d) (mapv str s)]))
                                     stale)))
        (let [state  (reload-state)
              order  (parse/topo-sort (parse/dependees (:namespaces state)))
              follow (into #{} cat (vals stale))
              sorted (filterv follow order)
              _      (swap! (state-atom)
                            (fn [s] (-> s
                                        (assoc :to-unload (vec (distinct (concat (reverse sorted) (:to-unload s)))))
                                        (assoc :to-load (vec (distinct (concat (:to-load s) sorted)))))))
              more   (run-clj-reload! (assoc plan :since nil) clj-opts)]
          (recur (-> result
                     (update :unloaded #(into (vec %) (:unloaded more)))
                     (update :loaded #(into (vec %) (:loaded more)))
                     (merge (select-keys more [:failed :exception])))
                 (inc n)
                 (into cascade
                       (map (fn [[d s]] {:definer (str d) :reloaded (mapv str s)}))
                       (sort-by key stale))))))))

(defn reload-scoped!
  "Reload the changes under `roots` — and only those.

   clj-reload holds ONE changed-set across every tracked dir, so a plain reload
   loads whatever any co-tenant has saved anywhere. This pass admits the
   changed files under `roots`, drags in the namespaces that depend on them
   (the cascade has to recompile those against the new vars, wherever they
   live), and DECLINES every other change: those files keep their baseline and
   stay pending for the reload that owns their root. `roots` nil or empty means
   every tracked dir.

   opts :force? true admits every tracked file under the roots whatever its
   mtime (see scope-plan): the repair for an image that diverged from disk
   without any file changing.

   opts :refresh-pinned? (default true): an admitted file whose namespace the
   pass will not reload (config :no-reload, a pinned protocol definer) is
   refreshed in place by hive-hot.pinned before the pass, and retried after
   it when a form failed, so the dependents the pass reloads find the vars
   the pinned source gained.

   A pass also runs when nothing under the roots changed but clj-reload holds
   work an earlier pass left queued (a namespace unloaded and never loaded, or
   one a caller queued): that work would otherwise wait for an unrelated edit.

   Queued work is attributed by file like a change is. A namespace an earlier
   pass left queued — typically one that FAILED to compile in an unscoped or
   another root's reload, which clj-reload replays on every later pass — whose
   files lie outside the roots and the cascade is WITHHELD: it sits this pass
   out and goes back in the queue afterwards, so one root's broken work in
   progress cannot fail every other root's reload, and its own root's reload
   still finds it.

   Protocol interlock (see hive-hot.protocols). Reloading a namespace that
   defines a protocol or interface orphans every implementation compiled
   against the old one. So a protocol definer in the cascade is either
     - reloaded, and then EVERY live namespace implementing it (defrecord,
       deftype, extend, extend-type, extend-protocol - whether or not the
       require graph or *loaded-libs* reaches it) and every direct dependent
       is reloaded after it, in dependency order, by a follow-up pass when
       clj-reload's own cascade missed one; or
     - PINNED - not reloaded in place - when it lies outside `roots` or one of
       its implementors is not tracked (a jar, a REPL namespace) and so could
       never be reloaded after it.

   Returns clj-reload's result plus:
     :success    bool
     :ms         elapsed
     :scoped?    true when roots were given
     :roots      the canonical roots
     :forced?    true when the pass ran with :force?
     :skipped    [ns-string ...]  changed outside the roots, NOT loaded
     :dragged    [ns-string ...]  changed outside the roots, loaded as dependents
     :unchanged? true when nothing under the roots had changed
     :pending?   true when the pass ran for queued work alone
     :withheld   [ns-string ...]  queued work outside the roots, NOT run and
                                  left queued (present only when non-empty)
     :multi-file {ns [path ...]}  loaded namespaces found in more than one file
     :protocol-cascade [{:definer ns-string :reloaded [ns-string ...]} ...]
                                  implementors a follow-up pass reloaded after
                                  a protocol definer (present only when one ran)
     :protocol-stale {ns-string [ns-string ...]}
                                  implementors STILL not reloaded after their
                                  definer (present only when non-empty)
     :pinned-protocols [{:ns :reason :implementors} ...]
                                  protocol definers in the cascade NOT reloaded
                                  in place (present only when non-empty)
     :pinned-refreshed [{:ns :file :evaluated :new :types :kept :drift :errors} ...]
                                  pinned namespaces refreshed in place (present
                                  only when one was)"
  ([roots] (reload-scoped! roots {}))
  ([roots opts]
   (ensure-initialized!)
   (notify! {:type :reload-start :opts (assoc opts :roots roots)})
   (events/emit-reload-start!)
   (let [start    (System/currentTimeMillis)
         state    (reload-state)
         plan     (scope-plan roots (select-keys opts [:force?]))
         pending? (boolean (seq (:queued plan)))
         nses-of  (fn [files]
                    (into [] (comp (mapcat #(file-namespaces state %)) (distinct) (map str))
                          files))
         skipped  (nses-of (:skipped plan))
         dragged  (nses-of (:dragged plan))
         clj-opts (select-keys opts [:log-fn])
         targets  (when (:refresh-pinned? opts true)
                    (pinned/targets plan (:no-reload (reload-config)) #(file-namespaces state %)))
         pass!    (fn []
                    (if (or (:since plan) pending?)
                      (-> (run-clj-reload! plan clj-opts)
                          (complete-protocol-cascade! plan clj-opts))
                      {:unloaded [] :loaded []}))
         [result refreshed] (if (seq targets) (pinned/around! targets pass!) [(pass!) nil])
         clean    (into [] (comp (filter #(empty? (:errors %))) (map :ns)) refreshed)
         _        (record-loaded! (:old-since plan) (concat (:loaded result) clean))
         multi    (multi-file-namespaces (:loaded result))
         out      (finish! result start)]
     (cond-> (assoc out
                    :scoped? (some? (:roots plan))
                    :roots (or (:roots plan) [])
                    :forced? (:forced? plan)
                    :skipped skipped
                    :dragged dragged
                    :unchanged? (nil? (:since plan))
                    :pending? (and pending? (nil? (:since plan))))
       (seq (:withheld plan)) (assoc :withheld (mapv str (sort (:withheld plan))))
       (seq (:pinned plan))   (assoc :pinned-protocols (protocols/pinned-report (:pinned plan)))
       (seq refreshed)        (assoc :pinned-refreshed (pinned/wire-report refreshed))
       (seq multi)            (assoc :multi-file multi)))))

(defn reload!
  "Reload changed namespaces and their dependents.

   Without :only this is `(reload-scoped! nil opts)`: every change the
   registry's per-file baseline has not seen, under every tracked dir -- which
   includes the changes an earlier SCOPED reload declined.

   Options:
   - :only  - :loaded | :all | #\"pattern\" -- clj-reload's explicit selection,
              passed straight through (bypasses the baseline)
   - :throw - Throw on error (default: false, returns result map)

   Emits events via hive-events:
   - :hot/reload-start before reload
   - :hot/reload-success or :hot/reload-error after

   Returns:
   {:success bool
    :unloaded [ns ...]
    :loaded [ns ...]
    :failed ns-or-nil
    :error message-or-nil -- the wrapper message followed by the root cause
    :root-cause {:message :class :ns :file :line :column} -- the innermost
      ex-cause of the failure (present only on failure)
    :exception throwable-or-nil
    :aliases-repaired [{:holder ns :alias sym :target ns
                        :action :reloaded|:realiased|:unaliased} ...] --
      present only when a namespace held an alias to a Namespace object the
      pass replaced (see `clj-reload-pass!`)
    :stale-registrations [{:registry :fx :id k :owner ns/name} ...] -- present
      only when the pass left a hive-events registry entry holding a function
      from code it just replaced, which happens when the registration is
      guarded so it runs once (see `stale-registrations`)
    :ms elapsed}

   Example:
   ```clojure
   (reload!)                        ; Reload changed
   (reload! {:only :all})           ; Reload everything
   (reload! {:only #\".*-test\"})   ; Reload matching
   ```"
  ([] (reload! {}))
  ([opts]
   (if-not (contains? opts :only)
     (reload-scoped! nil opts)
     (do
       (ensure-initialized!)
       (notify! {:type :reload-start :opts opts})
       (events/emit-reload-start!)
       (let [start     (System/currentTimeMillis)
             old-since (:since (reload-state) 0)
             result    (clj-reload-pass! (merge {:throw false} opts))]
         (record-loaded! old-since (:loaded result))
         (finish! result start))))))

(defn reload-all!
  "Force reload of all namespaces.

   Use sparingly - prefer reload! for incremental reloads."
  []
  (reload! {:only :all}))

;; =============================================================================
;; Status & Introspection
;; =============================================================================

(defn- component-row
  "Project one registry entry to wire-safe data.

   The registry holds the LIVE :on-reload / :on-error closures, and a status
   report is read by callers that serialize it, where a function is not a datum
   but a crash. The failure is also badly misleading: the only name in the error
   is the closure's class, so it accuses whoever registered the callback rather
   than the report that tried to carry it. What a reader can act on is WHETHER a
   callback is installed, never the object, so that is what this reports."
  [{:keys [ns on-reload on-error status last-reload]}]
  {:ns (str ns)
   :status status
   :last-reload last-reload
   :on-reload? (some? on-reload)
   :on-error? (some? on-error)})

(defn status
  "Get current hot-reload status.

   Every value here is DATA: the report crosses process and serialization
   boundaries (an MCP tool surface renders it as JSON), so live objects are
   projected rather than handed over. Callers that need the actual callbacks
   read the registry, not the report.

   Returns:
   {:initialized? bool
    :components {component-id {:ns str :status kw :last-reload ms
                               :on-reload? bool :on-error? bool}}
    :listener-count n
    :dirs [str ...]       tracked source dirs (when initialized)
    :since ms             clj-reload's change baseline (when initialized)
    :pending [ns ...]     namespaces changed on disk that no reload has loaded
                          yet (when initialized)}"
  []
  (let [init? @initialized?
        plan  (when init? (scope-plan nil))
        state (when init? (reload-state))]
    (cond-> {:initialized? init?
             :components (update-vals @registry component-row)
             :listener-count (count @listeners)}
      init? (assoc :dirs (mapv str (:dirs (reload-config)))
                   :since (:old-since plan)
                   :pending (into []
                                  (comp (mapcat #(file-namespaces state %))
                                        (distinct)
                                        (map str))
                                  (:want plan))))))

(defn reset-all!
  "Reset all registrations, the per-file baseline and the core dirs. Use in tests."
  []
  (clojure.core/reset! registry {})
  (clojure.core/reset! listeners {})
  (clojure.core/reset! initialized? false)
  (clojure.core/reset! seen {})
  (clojure.core/reset! core-dirs #{})
  (clojure.core/reset! dir-claims {})
  (clojure.core/reset! watch-claims {})
  nil)

;; =============================================================================
;; Convenience
;; =============================================================================

(defmacro with-reload
  "Execute body, then reload.

   Useful for REPL development:
   ```clojure
   (with-reload
     (spit \"src/my/service.clj\" new-code))
   ```"
  [& body]
  `(do
     ~@body
     (reload!)))

(defn find-namespaces
  "Find namespaces matching a pattern.
   Delegates to clj-reload/find-namespaces."
  [pattern]
  (reload/find-namespaces pattern))

;; =============================================================================
;; Watcher Integration
;; =============================================================================

;; State for active watcher/debouncer
(defonce ^:private watcher-state (atom nil))

(declare init-with-watcher!)

(defn- reinit-preserving!
  "Re-init clj-reload over DIRS' (and the given keep sets) WITHOUT resetting the
   change baseline, the per-file view, or the work a pass left pending: :since,
   :to-load, :to-unload and every namespace's :keep entries survive."
  [cfg dirs' no-reload' no-unload']
  (let [{:keys [since to-load to-unload namespaces]} (reload-state)]
    (reload/init {:dirs dirs' :no-reload no-reload' :no-unload no-unload'
                  :files (:files cfg) :reload-hook (:reload-hook cfg)
                  :unload-hook (:unload-hook cfg) :output (:output cfg)})
    (swap! (state-atom)
           (fn [s]
             (cond-> s
               since           (assoc :since since)
               (seq to-load)   (assoc :to-load (vec to-load))
               (seq to-unload) (assoc :to-unload (vec to-unload))
               true            (update :namespaces
                                       (fn [nses]
                                         (reduce-kv (fn [m ns {:keys [keep]}]
                                                      (if (and (seq keep) (contains? m ns))
                                                        (update-in m [ns :keep] #(merge keep %))
                                                        m))
                                                    nses namespaces))))))
    nil))

(defn extend-init!
  "Extend an initialized registry: union `dirs`, `no-reload` and `no-unload`
   into clj-reload's config WITHOUT resetting the change baseline, the
   per-file view, or the work a pass left pending — a change declined before
   this call is still pending after it, a namespace an earlier pass unloaded
   but never loaded is still queued, and a keep entry still stands. No-op when
   nothing is new. Restarts the file watcher, when one is running, over the
   union. The inverse is `remove-dirs!`.

   `:owner` (any value, e.g. an addon id) records who claims `dirs`; a dir
   stays tracked while an owner other than the one releasing it still claims
   it. Callers that pass none share one anonymous claim.

   Dirs are compared by canonical path: a root already tracked under another
   spelling is not added twice.

   Returns hive-hot.schema/ExtendInitReport {:dirs [...] :added [...]}."
  [{:keys [dirs no-reload no-unload owner]}]
  (swap! dir-claims dirs/claim owner (map canonical dirs))
  (let [cfg        (reload-config)
        cur-dirs   (vec (:dirs cfg))
        added      (dirs/plan-addition (mapv canonical cur-dirs)
                                         (map (juxt canonical identity) dirs))
        no-reload' (into (set (:no-reload cfg)) no-reload)
        no-unload' (into (set (:no-unload cfg)) no-unload)]
    (if (and (empty? added)
             (= no-reload' (set (:no-reload cfg)))
             (= no-unload' (set (:no-unload cfg))))
      {:dirs cur-dirs :added []}
      (let [dirs' (into cur-dirs added)]
        (reinit-preserving! cfg dirs' no-reload' no-unload')
        (when-let [opts (:opts @watcher-state)]
          (init-with-watcher! (assoc opts :dirs dirs')))
        {:dirs dirs' :added added}))))

(defn remove-dirs!
  "Stop tracking and watching `dirs` — the inverse of `extend-init!`, for a
   source root being plugged OUT. Drops them from clj-reload's :dirs WITHOUT
   resetting the change baseline, the per-file view or pending work, and
   restarts a running file watcher without them.

   A dir the INITIAL init declared (see `init!`; an uninitialized registry first
   adopts clj-reload's dirs as that initial set) is never removed: it is the
   host's own source, and is answered under :kept. A dir another owner still
   claims (see `extend-init!` :owner) is released for `:owner` only, stays
   tracked, and is answered under :kept and :shared. A dir that is not tracked
   is answered under :absent. Dirs are compared by canonical path and answered
   in the caller's spelling. Idempotent: a second call removes nothing.

   Returns hive-hot.schema/RemoveDirsReport:
     {:removed [...] :kept [...] :absent [...] :dirs [...] :shared {dir [owner]}}
   :dirs are the tracked dirs after the call."
  [{:keys [dirs owner]}]
  (ensure-initialized!)
  (let [cfg      (reload-config)
        cur-dirs (vec (:dirs cfg))
        spelled  (into {} (map (juxt canonical identity)) (reverse dirs))
        plan     (dirs/plan-removal (mapv canonical cur-dirs) (mapv canonical dirs)
                                    @core-dirs @dir-claims owner)
        gone     (set (:removed plan))
        dirs'    (into [] (remove #(gone (canonical %))) cur-dirs)
        caller   (fn [ks] (mapv spelled ks))]
    (reset! dir-claims (:claims plan))
    (when (seq gone)
      (reinit-preserving! cfg dirs' (:no-reload cfg) (:no-unload cfg))
      (when-let [opts (:opts @watcher-state)]
        (init-with-watcher! (update opts :dirs #(into [] (remove (fn [d] (gone (canonical d)))) %)))))
    {:removed (caller (:removed plan))
     :kept    (caller (:kept plan))
     :absent  (caller (:absent plan))
     :dirs    dirs'
     :shared  (into {} (map (fn [[d os]] [(spelled d) os])) (:shared plan))}))

(defn ensure-init!
  "`init!` when not yet initialized, else `extend-init!` — the idempotent way
   for a host to declare the dirs it needs without resetting a baseline another
   caller established. Returns {:initialized? true :fresh? bool :dirs :added}."
  [opts]
  (if @initialized?
    (assoc (extend-init! opts) :initialized? true :fresh? false)
    (do (init! opts)
        {:initialized? true :fresh? true
         :dirs (vec (:dirs (reload-config))) :added (vec (:dirs opts))})))

(defn changed-roots
  "The watched `dirs` that contain at least one of the changed `files`, as
   sorted canonical paths, each once.

   The watcher's debounced reload passes these to `reload-scoped!`, so a save
   under one repo reloads that repo (plus the namespaces that depend on it)
   and leaves a co-tenant's half-saved file under another watched dir pending
   for the reload that owns it. A file under no watched dir contributes no
   root."
  [dirs files]
  (let [roots (mapv canonical dirs)
        paths (mapv canonical files)]
    (into [] (comp (filter (fn [root] (some #(under-root? root %) paths)))
                   (distinct))
          (sort roots))))

(defn local-root-source-dirs
  "Existing source directories of :local/root libraries in a tools.deps basis.
   Library :paths are relative to their own root, never to the host cwd.
   The classpath roots in a basis may also contain jars and unrelated host
   paths, so only explicit local-root library entries are selected."
  [basis]
  (into []
        (comp (mapcat (fn [[_ {:keys [local/root paths]}]]
                        (when root
                          (for [path paths]
                            (io/file root path)))))
              (filter #(.isDirectory ^File %))
              (map canonical)
              (distinct))
        (:libs basis)))

(defn- current-local-root-dirs
  "Read the host's tools.deps basis when available. A deployed jar may not
   include clojure.java.basis; in that case explicit :dirs still work."
  []
  (if-let [current-basis (try (requiring-resolve 'clojure.java.basis/current-basis)
                              (catch java.io.FileNotFoundException _ nil))]
    (local-root-source-dirs (current-basis))
    []))

(defn init-with-watcher!
  "Initialize hive-hot with file watcher and coordinating debouncer.

   This wires together:
   - FileWatcher (from hive-hot.watcher)
   - CoordinatingDebouncer (from hive-hot.debounce)
   - reload! for actual reloading

   Options:
   - :dirs          - Source directories to watch (default: [\"src\"])
   - :claim-checker - Function returning set of claimed files
                      (default: (constantly #{}))
   - :debounce-ms   - Debounce window in ms (default: 100)
   - :no-reload     - Namespaces to never reload
   - :no-unload     - Namespaces to reload but not unload
   - :watch-local-roots? - Include existing source dirs of tools.deps
                          :local/root libraries (default: true)

   clj-reload is initialized through `ensure-init!`: an already-initialized
   registry is EXTENDED with the dirs, never reset, so a change made between
   init and watch is not silently taken as the baseline.

   The claim-checker is typically created via:
   ```clojure
   (events/make-claim-checker logic/get-all-claims)
   ```

   When a file changes:
   1. FileWatcher detects change
   2. Debouncer checks claim-checker
      - If file is claimed: buffer until released
      - If unclaimed: apply debounce-ms window
   3. After debounce: emit :file/changed, call reload!

   Example:
   ```clojure
   ;; Basic usage (no coordination)
   (init-with-watcher! {:dirs [\"src\" \"dev\"]})

   ;; With claim-aware coordination
   (init-with-watcher!
     {:dirs [\"src\"]
      :claim-checker (events/make-claim-checker logic/get-all-claims)})
   ```

   Returns :watching on success."
  ([] (init-with-watcher! {}))
  ([{:keys [dirs claim-checker debounce-ms no-reload no-unload watch-local-roots? watch-dirs]
     :or {dirs ["src"]
          claim-checker (constantly #{})
          debounce-ms 100
          watch-local-roots? true}
     :as opts}]
   (let [dirs (into (vec dirs) (remove (set (map canonical dirs)))
                    (if watch-local-roots? (current-local-root-dirs) []))
         ;; WHAT EMITS vs WHAT RELOADS. `dirs` are the reload dirs clj-reload
         ;; tracks; the watcher additionally emits :file/changed for the
         ;; emit-only paths (opts :watch-dirs plus every `add-watch-dirs!`
         ;; claim). Defaults to the reload dirs alone: unchanged behaviour.
         watched (watch-set dirs (concat watch-dirs (keys @watch-claims)))]
     ;; Initialize clj-reload — extending, never resetting, an initialized registry
     (ensure-init! (cond-> {:dirs dirs}
                     no-reload (assoc :no-reload no-reload)
                     no-unload (assoc :no-unload no-unload)))

     ;; Require watcher and debouncer namespaces dynamically
     (require 'hive-hot.watcher)
     (require 'hive-hot.debounce)

     (let [create-watcher (resolve 'hive-hot.watcher/create-watcher)
           watcher-start! (resolve 'hive-hot.watcher/start!)
           watcher-stop! (resolve 'hive-hot.watcher/stop!)
           create-debouncer (resolve 'hive-hot.debounce/create-debouncer)
           handle-event! (resolve 'hive-hot.debounce/handle-event!)
           stop-debouncer! (resolve 'hive-hot.debounce/stop-debouncer!)]

       ;; Stop existing watcher if any
       (when-let [state @watcher-state]
         (when-let [stop (:stop-fn state)]
           (stop)))

       ;; Create debouncer that triggers reload on file changes
       ;; Callback receives a set of file paths
       (let [debouncer (create-debouncer
                        (fn [files]
                          ;; Emit file/changed for EVERY watched file...
                          (doseq [file files]
                            (events/emit-file-changed! (str file) :modify))
                          ;; ...but reload only for files under a reload dir.
                          ;; An empty root set must NOT reach reload-scoped!,
                          ;; which reads empty as "every tracked dir".
                          (when-let [roots (seq (changed-roots dirs files))]
                            (reload-scoped! (vec roots))))
                        claim-checker
                        :cooldown-ms debounce-ms)
             ;; Create watcher
             watcher (create-watcher)]

         ;; Start watcher with callback that feeds events to debouncer
         (watcher-start! watcher watched
                         (fn [{:keys [file type]}]
                           (handle-event! debouncer {:file file :type type})))

         ;; Store state for cleanup (dirs for introspection, opts so extend-init!
         ;; can restart the watcher over a wider dir set)
         (reset! watcher-state
                 {:watcher watcher
                  :debouncer debouncer
                  :dirs dirs
                  :watched watched
                  :opts (assoc opts :dirs dirs :watch-local-roots? false)
                  :stop-fn (fn []
                             (watcher-stop! watcher)
                             (stop-debouncer! debouncer)
                             (reset! watcher-state nil))})

         :watching)))))

(defn stop-watcher!
  "Stop the file watcher if running."
  []
  (when-let [state @watcher-state]
    (when-let [stop (:stop-fn state)]
      (stop)
      :stopped)))

(defn watcher-status
  "Get watcher status.

   Returns nil if not watching, or map with:
   - :watching? true
   - :dirs        the RELOAD dirs (what clj-reload tracks)
   - :watch-dirs  every path the watcher EMITS :file/changed for: the reload
                  dirs plus the emit-only paths (see `add-watch-dirs!`)"
  []
  (when-let [state @watcher-state]
    {:watching? true
     :dirs (:dirs state)
     :watch-dirs (or (:watched state) (:dirs state))}))

(defn add-watch-dirs!
  "Claim `dirs` (directories or single files, e.g. deps.edn) as EMIT-ONLY watch
   paths for `owner`: the watcher reports :file/changed for them but clj-reload
   never tracks them, so the reload set is unchanged. A running watcher picks
   them up in place, without a restart (no lost event window); a watcher started
   later includes them. Idempotent.

   Returns {:watch-dirs [canonical ...] :added [canonical ...] :live? bool}:
   :live? true when a running watcher now covers them."
  [{:keys [dirs owner]}]
  (let [paths (into [] (comp (filter #(.exists (io/file %))) (map canonical) (distinct)) dirs)
        before (set (keys @watch-claims))
        _ (swap! watch-claims dirs/claim owner paths)
        added (filterv (complement before) paths)
        live? (when-let [{:keys [watcher dirs] :as st} @watcher-state]
                (let [add! (resolve 'hive-hot.watcher/add-paths!)
                      new  (remove (set (:watched st)) paths)]
                  (when (or (empty? new) (add! watcher new))
                    (swap! watcher-state update :watched #(watch-set (or % dirs) new))
                    true)))]
    {:watch-dirs (vec (sort (keys @watch-claims))) :added added :live? (boolean live?)}))

(defn remove-watch-dirs!
  "Release `owner`'s emit-only claim on `dirs`. A path another owner still
   claims stays watched. A running watcher is restarted without the released
   paths. Never touches the reload dirs. Returns {:watch-dirs [...] :removed [...]}."
  [{:keys [dirs owner]}]
  (let [paths (mapv canonical dirs)
        plan  (dirs/plan-removal (vec (keys @watch-claims)) paths #{} @watch-claims owner)]
    (reset! watch-claims (:claims plan))
    (when (and (seq (:removed plan)) @watcher-state)
      (when-let [opts (:opts @watcher-state)]
        (init-with-watcher! (update opts :watch-dirs #(remove (set (:removed plan)) (map canonical %))))))
    {:watch-dirs (vec (sort (keys @watch-claims))) :removed (:removed plan)}))

(defn watching-paths
  "Get list of directories being watched.
   Returns empty vector if not watching."
  []
  (or (:dirs @watcher-state) []))

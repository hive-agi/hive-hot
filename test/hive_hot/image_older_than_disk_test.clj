(ns hive-hot.image-older-than-disk-test
  "HOT-INJECT-STALE (kanban 20261214101347-11d88f3d), the core-plan half:
   a namespace the image loaded BEFORE its file changed on disk (a fast-forward
   the edit journal never saw) must be pending, also when clj-reload's own
   :since has since moved past the file's mtime."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [hive-hot.core :as hot]))

(def ^:private target 'hive.hot.older.target)
(def ^:private never-loaded 'hive.hot.older.never-loaded)

(def ^:dynamic *dir* nil)

(defn- forget! [sym]
  (remove-ns sym)
  (dosync (alter @#'clojure.core/*loaded-libs* disj sym)))

(defn- src-file ^java.io.File [sym]
  (io/file *dir* (str (-> (str sym) (str/replace "-" "_") (str/replace "." "/")) ".clj")))

(defn- write! [sym v mtime]
  (let [f (src-file sym)]
    (io/make-parents f)
    (spit f (str "(ns " sym ")\n(defn value [] " v ")\n"))
    (.setLastModified f mtime)
    f))

(defn- with-temp-root [f]
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory
                      "hive-hot-older-" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (binding [*dir* dir]
      (try
        (hot/reset-all!)
        (f)
        (finally
          (hot/reset-all!)
          (run! forget! [target never-loaded])
          (run! #(.delete ^java.io.File %) (reverse (file-seq dir))))))))

(use-fixtures :each with-temp-root)

(defn- load! [sym]
  (load-file (str (src-file sym)))
  (dosync (alter @#'clojure.core/*loaded-libs* conj sym)))

(defn- move-since! [t]
  (swap! @(find-var 'clj-reload.core/*state) assoc :since t))

(defn- pending [] (set (:pending (hot/status))))

(deftest a-file-newer-than-the-image-is-pending-after-since-moved-past-it
  (let [t0 (- (System/currentTimeMillis) 60000)]
    (write! target :v0 (+ t0 1000))
    (hot/init! {:dirs [(str *dir*)] :since t0})
    (load! target)
    (is (= :v0 ((ns-resolve target 'value))))
    (testing "the file moves on disk after the image loaded it"
      (write! target :v1 (+ t0 5000))
      (is (contains? (pending) (str target))))
    (testing "clj-reload's own :since moves past the file's mtime"
      (move-since! (+ t0 20000))
      (is (contains? (pending) (str target))
          "the registry's init floor, not :since, is the baseline for a loaded file")
      (let [r (hot/reload-scoped! [(str *dir*)])]
        (is (:success r) (pr-str (dissoc r :exception)))
        (is (false? (:unchanged? r)))
        (is (= :v1 ((ns-resolve target 'value))))))))

(deftest a-file-the-image-never-required-keeps-the-since-baseline
  (let [t0 (- (System/currentTimeMillis) 60000)]
    (write! never-loaded :v0 (+ t0 5000))
    (hot/init! {:dirs [(str *dir*)] :since t0})
    (move-since! (+ t0 20000))
    (is (not (contains? (pending) (str never-loaded)))
        "nothing loaded it, so there is no stale version to report")))

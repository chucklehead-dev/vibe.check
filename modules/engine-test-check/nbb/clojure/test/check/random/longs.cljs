(ns clojure.test.check.random.longs
  "nbb replacement for test.check's goog.math.Long wrapper.

  nbb is an advanced-compiled build, so goog.math.Long's methods are renamed
  and test.check's own wrapper cannot call them. This namespace offers the
  same functions over 64-bit BigInt values, wrapped in objects with the few
  goog.math.Long methods the rest of test.check calls. ClojureScript cannot
  write BigInt operators without js*, which nbb lacks, so they are small
  JavaScript functions."
  (:refer-clojure :exclude [+ * bit-xor bit-or bit-count unsigned-bit-shift-right])
  (:require [goog.string]))

;; nbb's goog.string has only format; test.check's generators call isNumeric.
(when-not (.-isNumeric goog.string)
  (set! (.-isNumeric goog.string) (fn [s] (not (re-find #"[^0-9]" (str s))))))

(def ^:private op
  (memoize (fn [expr] (js/Function. "a" "b" (str "return BigInt.asIntN(64, " expr ");")))))

(def ^:private add* (op "a + b"))
(def ^:private sub* (op "a - b"))
(def ^:private mul* (op "a * b"))
(def ^:private max* (js/Function. "return 9223372036854775807n;"))
(def ^:private min* (js/Function. "return -9223372036854775808n;"))
(def ^:private xor* (op "a ^ b"))
(def ^:private or* (op "a | b"))
(def ^:private shr* (op "a >> BigInt(b)"))
(def ^:private ushr* (op "BigInt.asUintN(64, a) >> BigInt(b)"))
(def ^:private high* (js/Function. "a" "return Number(BigInt.asIntN(32, a >> 32n));"))
(def ^:private low* (js/Function. "a" "return Number(BigInt.asUintN(32, a));"))
(def ^:private popcount*
  (js/Function. "a" "let x = BigInt.asUintN(64, a), n = 0; while (x) { n += Number(x & 1n); x >>= 1n; } return n;"))

(defn- wrap [b]
  #js {:v b
       :shiftRightUnsigned (fn [n] (wrap (ushr* b n)))
       :shiftRight (fn [n] (wrap (shr* b n)))
       :add (fn [y] (wrap (add* b (.-v y))))
       :xor (fn [y] (wrap (xor* b (.-v y))))
       :or (fn [y] (wrap (or* b (.-v y))))
       :toNumber (fn [] (js/Number b))
       :getLowBitsUnsigned (fn [] (low* b))
       :getHighBits (fn [] (high* b))})

(def ^:private typeof* (js/Function. "x" "return typeof x"))
(defn- long? [x] (and (some? x) (some? (.-v x)) (= "bigint" (typeof* (.-v x)))))

(defn unsigned-bit-shift-right [x n] (wrap (ushr* (.-v x) n)))
(defn + [x y] (wrap (add* (.-v x) (.-v y))))
(defn * [x y] (wrap (mul* (.-v x) (.-v y))))
(defn bit-xor [x y] (wrap (xor* (.-v x) (.-v y))))
(defn bit-or [x y] (wrap (or* (.-v x) (.-v y))))

(defn from-string [s radix]
  (let [negative? (= "-" (subs s 0 1))
        digits (if negative? (subs s 1) s)
        b (js/BigInt (str (case radix 16 "0x" 10 "") digits))]
    (wrap (js/BigInt.asIntN 64 (if negative? (sub* (js/BigInt 0) b) b)))))

(def ^:private two-63 (js/Math.pow 2 63))

(defn from-number
  "Like goog.math.Long/fromNumber: truncates, maps NaN to zero and saturates
  outside the 64-bit range."
  [x]
  (wrap (cond (js/isNaN x) (js/BigInt 0)
              (>= x two-63) (max*)
              (<= x (- two-63)) (min*)
              :else (js/BigInt (js/Math.trunc x)))))

(defn ->long
  "Coerces to long, or returns nil if not possible."
  [x]
  (cond (number? x) (from-number x)
        (long? x) x))

(def ONE (wrap (js/BigInt 1)))

(defn bit-count
  "The number of set bits in the given long, as a JS number."
  [x]
  (popcount* (.-v x)))

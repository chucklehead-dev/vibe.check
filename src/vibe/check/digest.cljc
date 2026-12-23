(ns vibe.check.digest
  "SHA-256 of the UTF-8 bytes of a string, in portable Clojure.

  Property fingerprints must be identical on every host, so the digest uses no
  host library: only integer arithmetic on values below 2^32, which every
  supported host represents exactly. Inputs are small canonical texts; speed is
  not a goal.")

(def ^:private k
  [0x428a2f98 0x71374491 0xb5c0fbcf 0xe9b5dba5 0x3956c25b 0x59f111f1 0x923f82a4 0xab1c5ed5
   0xd807aa98 0x12835b01 0x243185be 0x550c7dc3 0x72be5d74 0x80deb1fe 0x9bdc06a7 0xc19bf174
   0xe49b69c1 0xefbe4786 0x0fc19dc6 0x240ca1cc 0x2de92c6f 0x4a7484aa 0x5cb0a9dc 0x76f988da
   0x983e5152 0xa831c66d 0xb00327c8 0xbf597fc7 0xc6e00bf3 0xd5a79147 0x06ca6351 0x14292967
   0x27b70a85 0x2e1b2138 0x4d2c6dfc 0x53380d13 0x650a7354 0x766a0abb 0x81c2c92e 0x92722c85
   0xa2bfe8a1 0xa81a664b 0xc24b8b70 0xc76c51a3 0xd192e819 0xd6990624 0xf40e3585 0x106aa070
   0x19a4c116 0x1e376c08 0x2748774c 0x34b0bcb5 0x391c0cb3 0x4ed8aa4a 0x5b9cca4f 0x682e6ff3
   0x748f82ee 0x78a5636f 0x84c87814 0x8cc70208 0x90befffa 0xa4506ceb 0xbef9a3f7 0xc67178f2])

(def ^:private h0
  [0x6a09e667 0xbb67ae85 0x3c6ef372 0xa54ff53a 0x510e527f 0x9b05688c 0x1f83d9ab 0x5be0cd19])

(def ^:private mask 0xffffffff)

;; JavaScript bit operations act on signed 32-bit integers, so on
;; ClojureScript words are brought back to unsigned with >>> 0, and right
;; shifts are unsigned. Elsewhere words live in 64-bit integers.
(defn- u32 [x]
  #?(:cljs (unsigned-bit-shift-right x 0)
     :default (bit-and x mask)))

(defn- shr [x n]
  #?(:cljs (unsigned-bit-shift-right x n)
     :default (bit-shift-right x n)))

(defn- add32 [& xs] (u32 (reduce + 0 xs)))

(defn- rotr [x n]
  (u32 (bit-or (shr x n) (bit-shift-left x (- 32 n)))))

(defn- not32 [x] (bit-xor x mask))

(defn- invalid! [reason]
  (throw (ex-info "digest input must be valid Unicode text"
                  {:type ::invalid-text :reason reason})))

(defn- codepoints
  "Unicode code points of `s`. JVM-family hosts enumerate UTF-16 code units, so
  surrogate pairs are combined here; hosts that enumerate code points already
  never produce surrogates."
  [s]
  (loop [cs (seq s) out (transient [])]
    (if-let [c (first cs)]
      (let [code #?(:cljs (.charCodeAt ^string c 0) :default (int c))]
        (cond
          (<= 0xD800 code 0xDBFF)
          (let [lo (some-> (second cs) #?(:cljs (.charCodeAt 0) :default int))]
            (if (and lo (<= 0xDC00 lo 0xDFFF))
              (recur (nnext cs) (conj! out (+ 0x10000 (* (- code 0xD800) 0x400) (- lo 0xDC00))))
              (invalid! :unpaired-surrogate)))
          (<= 0xDC00 code 0xDFFF) (invalid! :unpaired-surrogate)
          :else (recur (next cs) (conj! out code))))
      (persistent! out))))

(defn utf-8
  "The UTF-8 octets of string `s`, as a vector of integers 0-255."
  [s]
  (when-not (string? s) (invalid! :string-required))
  (reduce (fn [out cp]
            (cond
              (< cp 0x80) (conj out cp)
              (< cp 0x800) (conj out (bit-or 0xC0 (bit-shift-right cp 6))
                                 (bit-or 0x80 (bit-and cp 0x3F)))
              (< cp 0x10000) (conj out (bit-or 0xE0 (bit-shift-right cp 12))
                                   (bit-or 0x80 (bit-and (bit-shift-right cp 6) 0x3F))
                                   (bit-or 0x80 (bit-and cp 0x3F)))
              (<= cp 0x10FFFF) (conj out (bit-or 0xF0 (bit-shift-right cp 18))
                                     (bit-or 0x80 (bit-and (bit-shift-right cp 12) 0x3F))
                                     (bit-or 0x80 (bit-and (bit-shift-right cp 6) 0x3F))
                                     (bit-or 0x80 (bit-and cp 0x3F)))
              :else (invalid! :invalid-codepoint)))
          []
          (codepoints s)))

(defn- power-of-two
  "2^n as an exact number, without bit shifts, which are 32-bit on
  JavaScript."
  [n]
  (loop [acc 1 n n] (if (pos? n) (recur (* acc 2) (dec n)) acc)))

(defn- pad [octets]
  (let [bit-length (* 8 (count octets))
        zeros (mod (- 55 (count octets)) 64)]
    (-> octets
        (conj 0x80)
        (into (repeat zeros 0))
        (into (for [shift (range 56 -1 -8)]
                (bit-and (quot bit-length (power-of-two shift)) 0xFF))))))

(defn- word [octets i]
  (+ (* (nth octets i) 0x1000000) (* (nth octets (+ i 1)) 0x10000)
     (* (nth octets (+ i 2)) 0x100) (nth octets (+ i 3))))

(defn- schedule [octets offset]
  (let [w (mapv #(word octets (+ offset (* 4 %))) (range 16))]
    (reduce (fn [w i]
              (let [w15 (nth w (- i 15)) w2 (nth w (- i 2))
                    s0 (bit-xor (rotr w15 7) (rotr w15 18) (shr w15 3))
                    s1 (bit-xor (rotr w2 17) (rotr w2 19) (shr w2 10))]
                (conj w (add32 (nth w (- i 16)) s0 (nth w (- i 7)) s1))))
            w (range 16 64))))

(defn- compress [state w]
  (let [[a b c d e f g h]
        (reduce (fn [[a b c d e f g h] i]
                  (let [s1 (bit-xor (rotr e 6) (rotr e 11) (rotr e 25))
                        ch (bit-xor (bit-and e f) (bit-and (not32 e) g))
                        t1 (add32 h s1 ch (nth k i) (nth w i))
                        s0 (bit-xor (rotr a 2) (rotr a 13) (rotr a 22))
                        maj (bit-xor (bit-and a b) (bit-and a c) (bit-and b c))
                        t2 (add32 s0 maj)]
                    [(add32 t1 t2) a b c (add32 d t1) e f g]))
                state (range 64))]
    (mapv add32 state [a b c d e f g h])))

(def ^:private hex-digits "0123456789abcdef")

(defn- hex-word [x]
  (apply str (for [shift (range 28 -1 -4)]
               (nth hex-digits (bit-and (shr x shift) 0xF)))))

(defn sha256
  "Lowercase hex SHA-256 of the UTF-8 bytes of string `text`."
  [text]
  (let [octets (pad (utf-8 text))]
    (apply str (map hex-word (reduce (fn [state offset] (compress state (schedule octets offset)))
                                     h0 (range 0 (count octets) 64))))))

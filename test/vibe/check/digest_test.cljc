(ns vibe.check.digest-test
  (:require [clojure.test :refer [deftest is]]
            [vibe.check.digest :as digest]))

(deftest sha256-matches-published-vectors
  (doseq [[text expected]
          {"" "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
           "abc" "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
           "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"
           "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
           ;; 55, 56 and 64 octets straddle the padding boundaries.
           (apply str (repeat 55 "a")) "9f4390f8d30c2dd92ec9f095b65e2b9ae9b0a925a5258e241c9f1e910f734318"
           (apply str (repeat 56 "a")) "b35439a4ac6f0948b6d6f9e3c6af0f5f590ce20f1bde7090ef7970686ec6738a"
           (apply str (repeat 64 "a")) "ffe054fe7ae0cb6dc65c3af9b61d5209f439851db43d0ba5997337df154668eb"}]
    (is (= expected (digest/sha256 text)) (pr-str text))))

(deftest sha256-hashes-utf-8-including-astral-characters
  (is (= [0xCE 0xBB 0xE2 0x86 0x92 0xF0 0x9D 0x84 0x9E] (digest/utf-8 "λ→𝄞")))
  (is (= "836d07e5c3509120350c84890cfc74ab0fc26feefed2af243504a4a4e8aacdc2"
         (digest/sha256 "λ→𝄞 hello"))))

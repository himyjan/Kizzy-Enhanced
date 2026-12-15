package com.himyjan.kizzy.ai;

import com.himyjan.kizzy.ai.IGemmaStreamCallback;

interface IGemmaHostService {
    void generateText(String prompt, in IGemmaStreamCallback callback);
    void generateWithAudio(in byte[] audioBytes, String prompt, in IGemmaStreamCallback callback);
}

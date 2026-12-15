package com.himyjan.kizzy.ai;

oneway interface IGemmaStreamCallback {
    void onChunk(String text);
    void onCompleted(String fullResponse);
    void onError(String message);
}

package com.himyjan.kizzy.assistant.di

import com.himyjan.kizzy.domain.rpc.ConversationConfig
import com.himyjan.kizzy.domain.rpc.RpcSessionConfig
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object VoiceAssistantDomainModule {

    @Provides
    @Singleton
    fun provideConversationConfig(): ConversationConfig = ConversationConfig()

    @Provides
    @Singleton
    fun provideRpcSessionConfig(): RpcSessionConfig = RpcSessionConfig()
}

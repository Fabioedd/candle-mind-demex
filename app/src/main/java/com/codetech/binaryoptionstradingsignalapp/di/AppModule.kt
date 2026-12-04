package com.codetech.binaryoptionstradingsignalapp.di

import android.content.Context
import com.codetech.binaryoptionstradingsignalapp.abstraction.domain.PythonStrategyEngine
import com.codetech.binaryoptionstradingsignalapp.abstraction.domain.PreSignalDetector
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.AppSettingsStore
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.TelegramNotifier
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.AlphaVantageService
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.repo.TradingRepository
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.repo.BacktestMemoryStore
import com.codetech.binaryoptionstradingsignalapp.abstraction.simulator.MarketDataSimulator
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun providePythonStrategyEngine(@dagger.hilt.android.qualifiers.ApplicationContext context: Context): PythonStrategyEngine = PythonStrategyEngine(context)

    @Provides
    @Singleton
    fun provideAppSettingsStore(@dagger.hilt.android.qualifiers.ApplicationContext context: Context): AppSettingsStore = AppSettingsStore(context)

    @Provides
    @Singleton
    fun provideTelegramNotifier(): TelegramNotifier = TelegramNotifier()

    @Provides
    @Singleton
    fun provideTwelveDataService(): AlphaVantageService {
        return AlphaVantageService()
    }

    @Provides
    @Singleton
    fun provideTradingRepository(
        apiService: AlphaVantageService,
        simulator: MarketDataSimulator,
        pythonStrategyEngine: PythonStrategyEngine,
        preSignalDetector: PreSignalDetector,
        backtestMemory: BacktestMemoryStore
    ): TradingRepository {
        return TradingRepository(apiService, simulator, pythonStrategyEngine, preSignalDetector, backtestMemory)
    }

    @Provides
    @Singleton
    fun provideMarketDataSimulator(): MarketDataSimulator {
        return MarketDataSimulator()
    }
}
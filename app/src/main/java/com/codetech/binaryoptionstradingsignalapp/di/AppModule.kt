package com.codetech.binaryoptionstradingsignalapp.di

import android.content.Context
import com.codetech.binaryoptionstradingsignalapp.abstraction.domain.LuaStrategyEngine
import com.codetech.binaryoptionstradingsignalapp.abstraction.domain.IndicatorsCalculator
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.AppSettingsStore
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.TelegramNotifier
import com.codetech.binaryoptionstradingsignalapp.abstraction.domain.SignalGenerator
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.AlphaVantageService
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.repo.TradingRepository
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
    fun provideLuaStrategyEngine(): LuaStrategyEngine = LuaStrategyEngine()

    @Provides
    @Singleton
    fun provideAppSettingsStore(@dagger.hilt.android.qualifiers.ApplicationContext context: Context): AppSettingsStore = AppSettingsStore(context)

    @Provides
    @Singleton
    fun provideTelegramNotifier(): TelegramNotifier = TelegramNotifier()

    @Provides
    @Singleton
    fun provideIndicatorsCalculator(): IndicatorsCalculator {
        return IndicatorsCalculator()
    }

    @Provides
    @Singleton
    fun provideSignalGenerator(
        calculator: IndicatorsCalculator
    ): SignalGenerator {
        return SignalGenerator(calculator)
    }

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
        signalGenerator: SignalGenerator,
        luaStrategyEngine: LuaStrategyEngine
    ): TradingRepository {
        return TradingRepository(apiService, simulator, signalGenerator, luaStrategyEngine)
    }

    @Provides
    @Singleton
    fun provideMarketDataSimulator(): MarketDataSimulator {
        return MarketDataSimulator()
    }
}
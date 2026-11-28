package com.imashnake.animite.api.mal.di

import com.anigooli.core.logging.AppLog
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.plugins.HttpResponseValidator
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logger
import io.ktor.client.plugins.logging.Logging
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    @Singleton
    @Provides
    fun provideSerialization() = Json {
        explicitNulls = false
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    @Singleton
    @Provides
    fun provideKtorClient(
        json: Json
    ): HttpClient {
        return HttpClient(CIO) {
            install(Logging) {
                logger = object : Logger {
                    override fun log(message: String) {
                        AppLog.i("MalApi", message)
                    }
                }
                level = LogLevel.INFO
            }
            HttpResponseValidator {
                handleResponseExceptionWithRequest { exception, request ->
                    AppLog.e("MalApi", "Request failed for ${request.url}: ${exception.message}", exception)
                }
            }
            install(ContentNegotiation) {
                json(json)
            }
            install(DefaultRequest) {
                url("https://api.myanimelist.net/v2/")
            }
        }
    }
}

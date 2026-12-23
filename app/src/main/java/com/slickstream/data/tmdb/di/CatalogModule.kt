package com.slickstream.data.tmdb.di

import android.content.Context
import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import com.slickstream.core.common.Tmdb
import com.slickstream.core.repository.CatalogRepository
import com.slickstream.data.tmdb.CatalogRepositoryImpl
import com.slickstream.data.tmdb.TmdbApi
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.Json
import okhttp3.Cache
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import java.io.File
import javax.inject.Named
import javax.inject.Qualifier
import javax.inject.Singleton

/**
 * Binds the catalog repository implementation to its interface.
 *
 * Hilt requires @Binds (abstract) and @Provides to live in separate modules, so the
 * concrete providers live in the [companion object] module below.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class CatalogModule {

    @Binds
    @Singleton
    abstract fun bindCatalogRepository(impl: CatalogRepositoryImpl): CatalogRepository
}

/** Qualifier for the TMDB-specific Retrofit instance (keeps it distinct from any other). */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class TmdbRetrofit

@Module
@InstallIn(SingletonComponent::class)
object CatalogProvidersModule {

    /** A page opens with ~28 list calls; OkHttp's default of 5 per host turned that into 6 waves. */
    private const val TMDB_PARALLELISM = 16
    private const val TMDB_CACHE_BYTES = 20L * 1024 * 1024
    private const val TMDB_MAX_AGE_SECONDS = 3600

    /** Keep every good answer for an hour. Age/Date come from TMDB's CDN and would make a fresh
     *  download look hours old. A 304 is included because its headers replace the stored ones. */
    private val tmdbCacheHeaders = Interceptor { chain ->
        val response = chain.proceed(chain.request())
        if (chain.request().method != "GET" || !(response.isSuccessful || response.code == 304)) {
            response
        } else {
            response.newBuilder()
                .removeHeader("Age")
                .removeHeader("Date")
                .removeHeader("Pragma")
                .removeHeader("Expires")
                .header("Cache-Control", "public, max-age=$TMDB_MAX_AGE_SECONDS")
                .build()
        }
    }

    /**
     * Injects TMDB auth into every request:
     *  - if [Tmdb.BEARER] is set, send `Authorization: Bearer <bearer>`
     *  - otherwise append `api_key=<key>` as a query parameter
     * Also forces JSON responses.
     */
    @Provides
    @Singleton
    @Named("tmdbAuth")
    fun provideTmdbAuthInterceptor(): Interceptor = Interceptor { chain ->
        val original = chain.request()
        val bearer = Tmdb.BEARER
        val builder = original.newBuilder()
            .header("Accept", "application/json")

        if (bearer.isNotBlank()) {
            builder.header("Authorization", "Bearer $bearer")
        } else {
            val url = original.url.newBuilder()
                .addQueryParameter("api_key", Tmdb.API_KEY)
                .build()
            builder.url(url)
        }
        chain.proceed(builder.build())
    }

    @Provides
    @Singleton
    @TmdbRetrofit
    fun provideTmdbRetrofit(
        @ApplicationContext context: Context,
        baseClient: OkHttpClient,
        json: Json,
        @Named("tmdbAuth") authInterceptor: Interceptor,
    ): Retrofit {
        // Reuse the shared client's config (timeouts, logging) and add TMDB auth. The dispatcher and
        // cache are TMDB-only: the add-on hosts may rate-limit, and their URLs can carry a debrid
        // token that must never reach the disk.
        val client = baseClient.newBuilder()
            .dispatcher(
                Dispatcher().apply {
                    maxRequests = 64
                    maxRequestsPerHost = TMDB_PARALLELISM
                },
            )
            .cache(Cache(File(context.cacheDir, "tmdb_http"), TMDB_CACHE_BYTES))
            .addInterceptor(authInterceptor)
            .addNetworkInterceptor(tmdbCacheHeaders)
            .build()

        val contentType = "application/json".toMediaType()
        return Retrofit.Builder()
            .baseUrl(Tmdb.BASE_URL)
            .client(client)
            .addConverterFactory(json.asConverterFactory(contentType))
            .build()
    }

    @Provides
    @Singleton
    fun provideTmdbApi(@TmdbRetrofit retrofit: Retrofit): TmdbApi =
        retrofit.create(TmdbApi::class.java)
}

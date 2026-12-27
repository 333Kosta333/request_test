# Spring Boot 3 + Java 21: Универсальное пакетное кэширование с Caffeine

Ниже собраны все необходимые классы, конфигурация и зависимости для реализации поштучного кэширования справочных данных (террбанки, орг. единицы, валюты, единицы измерения) при пакетных запросах (`Set<K> -> Map<K, V>`).

---

## 1. Зависимости (`pom.xml`)

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-cache</artifactId>
</dependency>
<dependency>
    <groupId>com.github.ben-manes.caffeine</groupId>
    <artifactId>caffeine</artifactId>
</dependency>
```

---

## 2. Конфигурация кэшей (`CacheConfig.java`)

Настраивает отдельные именованные кэши Caffeine с индивидуальными лимитами по размеру и времени жизни (TTL) для каждого справочника.

```java
package com.example.dictionary.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
@EnableCaching
public class CacheConfig {

    public static final String CURRENCIES_CACHE = "currenciesCache";
    public static final String UNITS_CACHE = "unitsCache";
    public static final String TERR_BANKS_CACHE = "terrBanksCache";
    public static final String ORG_UNITS_CACHE = "orgUnitsCache";

    @Bean
    public CacheManager cacheManager() {
        CaffeineCacheManager manager = new CaffeineCacheManager();

        // Валюты и единицы измерения: небольшие, редко меняющиеся справочники
        manager.registerCustomCache(CURRENCIES_CACHE,
                Caffeine.newBuilder()
                        .maximumSize(500)
                        .expireAfterWrite(Duration.ofHours(12))
                        .build());

        manager.registerCustomCache(UNITS_CACHE,
                Caffeine.newBuilder()
                        .maximumSize(1_000)
                        .expireAfterWrite(Duration.ofHours(12))
                        .build());

        // Террбанки и орг. единицы: могут обновляться чаще или содержать больше записей
        manager.registerCustomCache(TERR_BANKS_CACHE,
                Caffeine.newBuilder()
                        .maximumSize(500)
                        .expireAfterWrite(Duration.ofHours(2))
                        .build());

        manager.registerCustomCache(ORG_UNITS_CACHE,
                Caffeine.newBuilder()
                        .maximumSize(20_000)
                        .expireAfterWrite(Duration.ofHours(1))
                        .build());

        return manager;
    }
}
```

---

## 3. Универсальный сервис кэширования (`BatchCacheService.java`)

Единый компонент, реализующий паттерн *Cache-Aside* для пакетных запросов. Проверяет наличие каждого ключа в кэше, собирает промахи (`missedKeys`), вызывает переданную функцию загрузки только для отсутствующих данных и сохраняет результат.

```java
package com.example.dictionary.cache;

import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

@Service
public class BatchCacheService {

    private final CacheManager cacheManager;

    public BatchCacheService(CacheManager cacheManager) {
        this.cacheManager = cacheManager;
    }

    /**
     * Получает данные из кэша по набору ключей, дозагружая отсутствующие из внешнего источника.
     *
     * @param cacheName имя кэша из CacheConfig
     * @param keys      набор запрашиваемых ключей
     * @param valueType класс DTO или record
     * @param loader    функция загрузки данных по набору отсутствующих ключей
     * @param <K>       тип ключа
     * @param <V>       тип значения
     * @return Map с найденными в кэше и дозагруженными значениями
     */
    public <K, V> Map<K, V> getAll(
            String cacheName,
            Set<K> keys,
            Class<V> valueType,
            Function<Set<K>, Map<K, V>> loader
    ) {
        if (keys == null || keys.isEmpty()) {
            return Collections.emptyMap();
        }

        Cache cache = Objects.requireNonNull(
                cacheManager.getCache(cacheName),
                "Cache not found: " + cacheName
        );

        Map<K, V> result = new HashMap<>(keys.size());
        Set<K> missedKeys = new HashSet<>();

        // 1. Поштучно ищем ключи в кэше
        for (K key : keys) {
            if (key == null) {
                continue;
            }
            V cached = cache.get(key, valueType);
            if (cached != null) {
                result.put(key, cached);
            } else {
                missedKeys.add(key);
            }
        }

        // 2. Если есть промахи — идем во внешний источник только за недостающими ключами
        if (!missedKeys.isEmpty()) {
            Map<K, V> loaded = loader.apply(Collections.unmodifiableSet(missedKeys));
            if (loaded != null) {
                loaded.forEach((k, v) -> {
                    if (k != null && v != null) {
                        cache.put(k, v);
                        result.put(k, v);
                    }
                });
            }
        }

        return result;
    }

    /**
     * Полная очистка указанного кэша.
     */
    public void evictAll(String cacheName) {
        Cache cache = cacheManager.getCache(cacheName);
        if (cache != null) {
            cache.clear();
        }
    }

    /**
     * Удаление конкретных ключей из указанного кэша.
     */
    public <K> void evictKeys(String cacheName, Set<K> keys) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        Cache cache = cacheManager.getCache(cacheName);
        if (cache != null) {
            keys.forEach(cache::evict);
        }
    }
}
```

---

## 4. Интерфейсы внешних клиентов (заглушки для примера)

```java
package com.example.dictionary.client;

import com.example.dictionary.service.CurrencyDictionaryService.CurrencyDto;
import com.example.dictionary.service.OrgUnitDictionaryService.OrgUnitDto;
import com.example.dictionary.service.TerrBankDictionaryService.TerrBankDto;
import com.example.dictionary.service.UnitDictionaryService.UnitDto;

import java.util.Map;
import java.util.Set;

public interface CurrencyRestClient {
    Map<String, CurrencyDto> fetchByCodes(Set<String> codes);
}

public interface UnitRestClient {
    Map<String, UnitDto> fetchByCodes(Set<String> codes);
}

public interface TerrBankRestClient {
    Map<String, TerrBankDto> fetchByCodes(Set<String> codes);
}

public interface OrgUnitRestClient {
    Map<String, OrgUnitDto> fetchByIds(Set<String> ids);
}
```

---

## 5. Прикладные сервисы справочников

Каждый сервис изолирован, использует свой `record` и делегирует кэширование в `BatchCacheService`.

### 5.1. Валюты (`CurrencyDictionaryService.java`)

```java
package com.example.dictionary.service;

import com.example.dictionary.cache.BatchCacheService;
import com.example.dictionary.client.CurrencyRestClient;
import com.example.dictionary.config.CacheConfig;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Set;

@Service
public class CurrencyDictionaryService {

    private final BatchCacheService batchCacheService;
    private final CurrencyRestClient currencyRestClient;

    public record CurrencyDto(String code, String name) {}

    public CurrencyDictionaryService(BatchCacheService batchCacheService,
                                     CurrencyRestClient currencyRestClient) {
        this.batchCacheService = batchCacheService;
        this.currencyRestClient = currencyRestClient;
    }

    public Map<String, CurrencyDto> getCurrencies(Set<String> codes) {
        return batchCacheService.getAll(
                CacheConfig.CURRENCIES_CACHE,
                codes,
                CurrencyDto.class,
                currencyRestClient::fetchByCodes
        );
    }
}
```

### 5.2. Единицы измерения (`UnitDictionaryService.java`)

```java
package com.example.dictionary.service;

import com.example.dictionary.cache.BatchCacheService;
import com.example.dictionary.client.UnitRestClient;
import com.example.dictionary.config.CacheConfig;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Set;

@Service
public class UnitDictionaryService {

    private final BatchCacheService batchCacheService;
    private final UnitRestClient unitRestClient;

    public record UnitDto(String code, String text) {}

    public UnitDictionaryService(BatchCacheService batchCacheService,
                                 UnitRestClient unitRestClient) {
        this.batchCacheService = batchCacheService;
        this.unitRestClient = unitRestClient;
    }

    public Map<String, UnitDto> getUnits(Set<String> codes) {
        return batchCacheService.getAll(
                CacheConfig.UNITS_CACHE,
                codes,
                UnitDto.class,
                unitRestClient::fetchByCodes
        );
    }
}
```

### 5.3. Территориальные банки (`TerrBankDictionaryService.java`)

```java
package com.example.dictionary.service;

import com.example.dictionary.cache.BatchCacheService;
import com.example.dictionary.client.TerrBankRestClient;
import com.example.dictionary.config.CacheConfig;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Set;

@Service
public class TerrBankDictionaryService {

    private final BatchCacheService batchCacheService;
    private final TerrBankRestClient terrBankRestClient;

    public record TerrBankDto(String code, String title) {}

    public TerrBankDictionaryService(BatchCacheService batchCacheService,
                                     TerrBankRestClient terrBankRestClient) {
        this.batchCacheService = batchCacheService;
        this.terrBankRestClient = terrBankRestClient;
    }

    public Map<String, TerrBankDto> getTerrBanks(Set<String> codes) {
        return batchCacheService.getAll(
                CacheConfig.TERR_BANKS_CACHE,
                codes,
                TerrBankDto.class,
                terrBankRestClient::fetchByCodes
        );
    }
}
```

### 5.4. Организационные единицы (`OrgUnitDictionaryService.java`)

```java
package com.example.dictionary.service;

import com.example.dictionary.cache.BatchCacheService;
import com.example.dictionary.client.OrgUnitRestClient;
import com.example.dictionary.config.CacheConfig;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Set;

@Service
public class OrgUnitDictionaryService {

    private final BatchCacheService batchCacheService;
    private final OrgUnitRestClient orgUnitRestClient;

    public record OrgUnitDto(String id, String code, String title) {}

    public OrgUnitDictionaryService(BatchCacheService batchCacheService,
                                    OrgUnitRestClient orgUnitRestClient) {
        this.batchCacheService = batchCacheService;
        this.orgUnitRestClient = orgUnitRestClient;
    }

    public Map<String, OrgUnitDto> getOrgUnits(Set<String> ids) {
        return batchCacheService.getAll(
                CacheConfig.ORG_UNITS_CACHE,
                ids,
                OrgUnitDto.class,
                orgUnitRestClient::fetchByIds
        );
    }
}
```

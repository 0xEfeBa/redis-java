package com.redisjava.spring;

import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.stereotype.Service;

import java.util.concurrent.atomic.AtomicInteger;

/** A plain Spring Boot application, as a user would write it. */
@SpringBootApplication
@EnableCaching
public class TestApplication {

    /** A service whose results are cached in J-Redis through Spring's cache abstraction. */
    @Service
    public static class PriceService {
        private final AtomicInteger calls = new AtomicInteger();

        /** @return how many times the method body actually ran. */
        public int calls() {
            return calls.get();
        }

        @Cacheable("prices")
        public String price(String product) {
            calls.incrementAndGet();
            return product + ":" + (100 + product.length());
        }
    }
}

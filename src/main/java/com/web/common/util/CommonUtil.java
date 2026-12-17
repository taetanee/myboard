package com.web.common.util;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

@Component
public class CommonUtil {

    @Autowired
    private StringRedisTemplate redisTemplate;

    static public boolean isEmptyOrNull(String str) {
        if (str != null && !str.isEmpty()) {
            return false;
        } else {
            return true;
        }
    }

    public String getCache(String key) {
        try {
            return redisTemplate.opsForValue().get(key);
        } catch (Exception e) {
            return null;
        }
    }

    // 캐시 키마다 잠금 하나: 캐시가 비었을 때 동시에 들어온 요청이 한꺼번에 외부 사이트로 가지 않게,
    // 한 요청만 새로 받고 나머지는 기다렸다가 그 결과(캐시)를 쓴다. 서버가 한 대라 JVM 잠금으로 충분하다
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

    public Object lockFor(String key) {
        return locks.computeIfAbsent(key, k -> new Object());
    }

    /**
     * key 를 1 올리고 올린 값을 준다. 처음 만들어질 때(1)만 seconds 뒤에 사라지게 한다 → "seconds 안에 몇 번" 세기.
     * Redis 가 안 되면 0 (세지 못했으니 막지 않는다)
     */
    public long incrWithin(String key, long seconds) {
        try {
            Long n = redisTemplate.opsForValue().increment(key);
            if (n != null && n == 1) redisTemplate.expire(key, seconds, TimeUnit.SECONDS);
            return n == null ? 0 : n;
        } catch (Exception e) {
            return 0;
        }
    }

    public void setCache(String key, String value, long timeoutSeconds) {
        try {
            if (value != null && !value.isEmpty()) {
                redisTemplate.opsForValue().set(key, value, timeoutSeconds, TimeUnit.SECONDS);
            }
        } catch (Exception e) {
            // 로깅 생략
        }
    }

}

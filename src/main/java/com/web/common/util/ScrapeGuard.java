package com.web.common.util;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 외부 사이트(야후 · CNN · 네이버 등)를 부르기 전후에 거치는 차단 방지 장치. 기록은 Redis 에 둔다.
 * 사이트(호스트)마다 세므로, 같은 야후 주소를 쓰는 미국 증시 현황 · 수익률 · 인기 ETF · 시가총액이 한 카운터를 나눠 쓴다.
 *
 * 1) before(host): 분당 호출 상한을 넘었거나 그 사이트가 쉬는 중이면 예외 → 부르는 쪽은 캐시 · 예비값을 준다
 * 2) after(host, code): 막힘 신호(429 · 403 · 999)면 그 사이트 전체를 쉰다. 6시간 안에 또 막히면 5분 → 10분 → 20분 … 최대 1시간
 *
 * Redis 가 안 되면 세지 못하므로 막지 않는다 (캐시도 없는 상황이라 막으면 화면이 아예 빈다)
 */
@Component
@Slf4j
public class ScrapeGuard {

    private static final long BLOCK_BASE_SECONDS = 5 * 60;
    private static final long BLOCK_MAX_SECONDS = 60 * 60;
    private static final long STRIKE_WINDOW_SECONDS = 6 * 60 * 60;

    @Autowired
    private CommonUtil commonUtil;

    /**
     * 분당 상한. 평소 쓰는 양보다 넉넉히 잡고, 코드가 잘못돼 한꺼번에 두드리는 것만 막는다.
     * - 야후: 시가총액 S&P 500 미니 차트를 처음 채울 때 1분 안에 50번 남짓이 가장 많다 (종목별 캐시라 그 뒤로는 적다)
     * - 네이버: 코스피 100종목 지표 + ETF 분배율 28종목을 하루 한 번 몰아 받는다
     * - CNN: 3시간에 1~3번
     */
    static int perMinuteLimit(String host) {
        if (host.endsWith("cnn.io") || host.endsWith("cnn.com")) return 6;
        if (host.endsWith("yahoo.com")) return 120;
        if (host.endsWith("naver.com")) return 240;
        return 60;
    }

    public void before(String host) throws Exception {
        if (commonUtil.getCache("guard:block:" + host) != null) throw new Exception(host + " 막힘 의심으로 쉬는 중");
        long minute = System.currentTimeMillis() / 60000;
        if (commonUtil.incrWithin("guard:rate:" + host + ":" + minute, 120) > perMinuteLimit(host)) {
            throw new Exception(host + " 분당 호출 상한 넘음");
        }
    }

    public void after(String host, int code) {
        if (code != 429 && code != 403 && code != 999) return;
        long strikes = Math.max(1, commonUtil.incrWithin("guard:strikes:" + host, STRIKE_WINDOW_SECONDS));
        long seconds = Math.min(BLOCK_MAX_SECONDS, BLOCK_BASE_SECONDS << Math.min(strikes - 1, 10));
        commonUtil.setCache("guard:block:" + host, String.valueOf(code), seconds);
        log.warn("[guard] {} 가 HTTP {} 로 막음: {}초 동안 이 사이트는 부르지 않음 ({}번째)", host, code, seconds, strikes);
    }
}

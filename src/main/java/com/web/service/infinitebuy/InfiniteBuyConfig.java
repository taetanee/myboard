package com.web.service.infinitebuy;

import lombok.Getter;
import lombok.Setter;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.math.BigDecimal;

/**
 * 무한매수법 설정 (MongoDB infiniteBuyConfig 컬렉션, 단일 문서)
 * 안전을 위해 기본값은 enabled=false, dryRun=true
 */
@Getter @Setter
@Document(collection = "infiniteBuyConfig")
public class InfiniteBuyConfig {

	public static final String DEFAULT_ID = "default";

	public static final String EXHAUSTED_HOLD        = "HOLD";        // 소진 시 매수 중단, 매도 주문만 유지
	public static final String EXHAUSTED_QUARTER_MOC = "QUARTER_MOC"; // 소진 시 1/4 MOC 매도 (쿼터손절)

	@Id
	private String id = DEFAULT_ID;

	private boolean enabled = false;   // 스케줄 자동 실행 여부
	private boolean dryRun  = true;    // true면 주문을 보내지 않고 계획만 기록

	private String symbol   = "TQQQ";
	private String exchange = "NASD";  // 한투 해외주문 거래소 코드 (NASD / NYSE / AMEX)

	private BigDecimal principal = BigDecimal.ZERO; // 원금 (USD)
	private int splits = 40;                         // 분할 수

	private BigDecimal targetPct          = new BigDecimal("10"); // 3/4 지정가 매도 목표 (평단 대비 %)
	private BigDecimal quarterSellPct     = new BigDecimal("5");  // 1/4 LOC 매도 (평단 대비 %), 큰수 매수가는 이 가격 - 0.01
	private BigDecimal firstBuyPremiumPct = new BigDecimal("15"); // 첫 매수 큰수 LOC (전일종가 대비 %)

	private String exhaustedAction = EXHAUSTED_HOLD;
}

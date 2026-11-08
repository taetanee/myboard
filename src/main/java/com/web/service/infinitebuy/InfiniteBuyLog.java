package com.web.service.infinitebuy;

import lombok.Getter;
import lombok.Setter;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** 무한매수법 일별 실행 기록 (MongoDB infiniteBuyLog 컬렉션) */
@Getter @Setter
@Document(collection = "infiniteBuyLog")
public class InfiniteBuyLog {

	public static final String STATUS_ORDERED = "ORDERED"; // 전체 주문 성공
	public static final String STATUS_PARTIAL = "PARTIAL"; // 일부 주문 실패
	public static final String STATUS_FAILED  = "FAILED";  // 전체 실패 또는 실행 오류
	public static final String STATUS_DRY_RUN = "DRY_RUN"; // 모의실행 (주문 미전송)

	@Id
	private String id;            // {symbol}_{tradeDate}_{LIVE|DRY}
	private String symbol;
	private String tradeDate;     // 미국 동부 기준 거래일 yyyy-MM-dd
	private String runAt;         // KST 실행 시각
	private String trigger;       // SCHEDULE / MANUAL
	private boolean live;
	private String status;
	private String message;

	private int qty;
	private BigDecimal avgPrice;
	private BigDecimal prevClose;
	private BigDecimal lastPrice;
	private BigDecimal unit;
	private BigDecimal t;
	private String phase;
	private List<String> warnings = new ArrayList<>();
	private List<OrderResult> orders = new ArrayList<>();

	@Getter @Setter
	public static class OrderResult {
		private String side;
		private String type;
		private int qty;
		private BigDecimal price;
		private String label;
		private boolean success;
		private String orderNo;
		private String message;
	}
}

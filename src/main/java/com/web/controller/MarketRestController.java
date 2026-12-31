package com.web.controller;

import com.web.common.CommonResponse;
import com.web.service.MarketCapService;
import com.web.service.MarketService;
import com.web.service.MarketVideoService;
import io.swagger.annotations.Api;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Api(tags = "시장 심리")
@RestController
@RequestMapping("/market")
@Slf4j
public class MarketRestController {

	@Autowired
	private MarketService marketService;

	@Autowired
	private MarketCapService marketCapService;

	@Autowired
	private MarketVideoService marketVideoService;

	// VIX · CNN 공포탐욕지수 · 나스닥 MDD (프론트 /market-sentiment 페이지)
	@GetMapping("/sentiment")
	public ResponseEntity<?> sentiment() throws Exception {
		CommonResponse response = new CommonResponse();
		response.setResult(marketService.getMarketSentiment());
		return ResponseEntity.ok(response);
	}

	// 오늘 하루(1일 차트): S&P 500 · 나스닥 5분봉, 전일 종가 대비 % (프론트 시장 심리 '현재' 탭)
	@GetMapping("/intraday")
	public ResponseEntity<?> intraday() throws Exception {
		CommonResponse response = new CommonResponse();
		response.setResult(marketService.getIntraday());
		return ResponseEntity.ok(response);
	}

	// S&P 500 · 나스닥 연평균 수익률 · 연도별 수익률 (프론트 /market/returns 페이지)
	@GetMapping("/returns")
	public ResponseEntity<?> returns() throws Exception {
		CommonResponse response = new CommonResponse();
		response.setResult(marketService.getMarketReturns());
		return ResponseEntity.ok(response);
	}

	// 시가총액 1~100위 + PER · PBR · 배당 (프론트 /market/marketcap 페이지). market: world(기본) · nyse · nasdaq
	@GetMapping("/marketcap")
	public ResponseEntity<?> marketCap(@RequestParam(defaultValue = "world") String market) throws Exception {
		CommonResponse response = new CommonResponse();
		response.setResult(marketCapService.getMarketCap(market));
		return ResponseEntity.ok(response);
	}

	// 시가총액 탭 실시간 등락 (마지막 거래일 15분봉, 전일 종가 대비)
	@GetMapping("/marketcap/live")
	public ResponseEntity<?> marketCapLive(@RequestParam(defaultValue = "world") String market) throws Exception {
		CommonResponse response = new CommonResponse();
		response.setResult(marketCapService.getMarketCapLive(market));
		return ResponseEntity.ok(response);
	}

	// 주요 ETF 등락 미니 차트 (프론트 /market/etf 페이지)
	@GetMapping("/etf/spark")
	public ResponseEntity<?> etfSpark() throws Exception {
		CommonResponse response = new CommonResponse();
		response.setResult(marketCapService.getEtfSparks());
		return ResponseEntity.ok(response);
	}

	// 주요 ETF 실시간 등락 (마지막 거래일 5분봉, 전일 종가 대비)
	@GetMapping("/etf/live")
	public ResponseEntity<?> etfLive() throws Exception {
		CommonResponse response = new CommonResponse();
		response.setResult(marketCapService.getEtfLive());
		return ResponseEntity.ok(response);
	}

	// 주요 ETF 분배율 (최근 12개월, 네이버 증권)
	@GetMapping("/etf/dividend")
	public ResponseEntity<?> etfDividend() throws Exception {
		CommonResponse response = new CommonResponse();
		response.setResult(marketCapService.getEtfDividends());
		return ResponseEntity.ok(response);
	}

	// VIX 현재값 · 전일 대비 · 상태 (STABLE / NERVOUS / DANGER / PANIC / ERROR)
	@GetMapping("/vix")
	public ResponseEntity<?> vix() {
		CommonResponse response = new CommonResponse();
		response.setResult(marketService.getVixIndex());
		return ResponseEntity.ok(response);
	}

	// ───────────────────────── 투자 마인드 추천 영상 (관리자가 추가 · 삭제) ─────────────────────────

	// 보이는 영상 목록, 넣은 순 (누구나)
	@GetMapping("/videos")
	public ResponseEntity<?> videos() {
		CommonResponse response = new CommonResponse();
		response.setResult(marketVideoService.listVideos());
		return ResponseEntity.ok(response);
	}
}

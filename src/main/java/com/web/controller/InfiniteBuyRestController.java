package com.web.controller;

import com.web.common.CommonResponse;
import com.web.common.Const;
import com.web.service.infinitebuy.InfiniteBuyService;
import io.swagger.annotations.Api;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@Api(tags = "무한매수법 자동매매")
@RestController
@RequestMapping("/infiniteBuy")
@Slf4j
public class InfiniteBuyRestController {

	@Autowired
	private InfiniteBuyService infiniteBuyService;

	@GetMapping("/status")
	public ResponseEntity<?> status(@RequestHeader("X-Admin-Key") String adminKey) throws Exception {
		infiniteBuyService.requireAdmin(adminKey);
		CommonResponse response = new CommonResponse();
		response.setResult(infiniteBuyService.getStatus());
		return ResponseEntity.ok(response);
	}

	@PutMapping("/config")
	public ResponseEntity<?> saveConfig(@RequestHeader("X-Admin-Key") String adminKey,
										@RequestBody Map<String, Object> param) throws Exception {
		infiniteBuyService.requireAdmin(adminKey);
		CommonResponse response = new CommonResponse();
		try {
			response.setResult(infiniteBuyService.saveConfig(param));
		} catch (IllegalArgumentException e) {
			response.setResultCode(Const.NOT_INVALID_PARAM_ERROR);
			response.setResultMsg(e.getMessage());
		}
		return ResponseEntity.ok(response);
	}

	/** 수동 실행. dryRun 설정이면 계획만 기록하고, 아니면 실제 주문을 낸다 */
	@PostMapping("/run")
	public ResponseEntity<?> run(@RequestHeader("X-Admin-Key") String adminKey) throws Exception {
		infiniteBuyService.requireAdmin(adminKey);
		CommonResponse response = new CommonResponse();
		try {
			response.setResult(infiniteBuyService.run(InfiniteBuyService.TRIGGER_MANUAL));
		} catch (IllegalStateException e) {
			response.setResultCode(Const.BAD_REQUEST);
			response.setResultMsg(e.getMessage());
		}
		return ResponseEntity.ok(response);
	}
}

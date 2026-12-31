package com.web.controller;

import com.web.common.CommonResponse;
import com.web.service.AdminMemoService;
import io.swagger.annotations.Api;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** 관리자 메모. 모두 X-Admin-Key 헤더가 맞아야 하고, 결과는 늘 메모 목록 */
@Api(tags = "관리자 메모")
@RestController
@RequestMapping("/admin/memos")
public class AdminMemoRestController {

	private static final String KEY = "X-Admin-Key";

	@Autowired
	private AdminMemoService adminMemoService;

	@GetMapping
	public ResponseEntity<?> list(@RequestHeader(value = KEY, required = false) String adminKey) throws Exception {
		return ok(adminMemoService.list(adminKey));
	}

	@PostMapping
	public ResponseEntity<?> add(@RequestHeader(value = KEY, required = false) String adminKey,
								 @RequestBody Map<String, Object> param) throws Exception {
		return ok(adminMemoService.add(adminKey, param));
	}

	@PutMapping("/{idx}")
	public ResponseEntity<?> update(@RequestHeader(value = KEY, required = false) String adminKey,
									@PathVariable long idx, @RequestBody Map<String, Object> param) throws Exception {
		return ok(adminMemoService.update(adminKey, idx, param));
	}

	@DeleteMapping("/{idx}")
	public ResponseEntity<?> remove(@RequestHeader(value = KEY, required = false) String adminKey,
									@PathVariable long idx) throws Exception {
		return ok(adminMemoService.remove(adminKey, idx));
	}

	private static ResponseEntity<?> ok(Object result) {
		CommonResponse response = new CommonResponse();
		response.setResult(result);
		return ResponseEntity.ok(response);
	}
}

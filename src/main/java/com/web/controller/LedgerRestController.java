package com.web.controller;

import com.web.common.CommonResponse;
import com.web.service.LedgerService;
import io.swagger.annotations.Api;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@Api(tags = "가계부")
@RestController
@RequestMapping("/ledger")
public class LedgerRestController {

	@Autowired
	private LedgerService ledgerService;

	private static ResponseEntity<?> ok(Object result) {
		CommonResponse response = new CommonResponse();
		response.setResult(result);
		return ResponseEntity.ok(response);
	}

	// ───────────────────────── 계정 ─────────────────────────

	@PostMapping("/signup")
	public ResponseEntity<?> signup(@RequestBody Map<String, Object> param) throws Exception {
		// inviteCode 가 있으면 그 가계부에 들어가고, 없으면 새 가계부를 만든다
		return ok(ledgerService.signup((String) param.get("loginId"), (String) param.get("password"),
				(String) param.get("name"), (String) param.get("inviteCode")));
	}

	@PostMapping("/login")
	public ResponseEntity<?> login(@RequestBody Map<String, Object> param) throws Exception {
		return ok(ledgerService.login((String) param.get("loginId"), (String) param.get("password")));
	}

	@PostMapping("/logout")
	public ResponseEntity<?> logout(@RequestHeader(value = "X-Auth-Token", required = false) String token) {
		ledgerService.logout(token);
		return ok(null);
	}

	@GetMapping("/me")
	public ResponseEntity<?> me(@RequestHeader(value = "X-Auth-Token", required = false) String token) throws Exception {
		return ok(ledgerService.me(token));
	}

	@PutMapping("/me/name")
	public ResponseEntity<?> updateName(@RequestHeader(value = "X-Auth-Token", required = false) String token,
										@RequestBody Map<String, Object> param) throws Exception {
		return ok(ledgerService.updateName(token, (String) param.get("name")));
	}

	// 내 색 (#RRGGBB, 빈 값이면 기본 색)
	@PutMapping("/me/color")
	public ResponseEntity<?> updateColor(@RequestHeader(value = "X-Auth-Token", required = false) String token,
										 @RequestBody Map<String, Object> param) throws Exception {
		return ok(ledgerService.updateColor(token, (String) param.get("color")));
	}

	// 결제수단 (사람마다 따로, 같은 가계부 사람이면 서로 고칠 수 있다). 모두 같은 가계부 사람들의 결제수단 전체 [{id, name, owner}] 를 돌려준다
	// 추가는 owner(같은 가계부 사람 id)를 주면 그 사람 목록에, 없으면 내 목록에
	@PostMapping("/pays")
	public ResponseEntity<?> addPay(@RequestHeader(value = "X-Auth-Token", required = false) String token,
									@RequestBody Map<String, Object> param) throws Exception {
		Object owner = param.get("owner");
		return ok(ledgerService.addPay(token, (String) param.get("name"),
				owner instanceof Number ? Long.valueOf(((Number) owner).longValue()) : null));
	}

	// 분류: 공동분류(가계부마다) + 개인분류(사람마다). 모두 공동분류 + 같은 가계부 사람들의 개인분류 전체 [{id, name, shared, owner}] 를 돌려준다
	// 개인분류 추가는 owner(같은 가계부 사람 id)를 주면 그 사람 목록에, 없으면 내 목록에
	@PostMapping("/cats")
	public ResponseEntity<?> addCat(@RequestHeader(value = "X-Auth-Token", required = false) String token,
									@RequestBody Map<String, Object> param) throws Exception {
		Object owner = param.get("owner");
		return ok(ledgerService.addCat(token, (String) param.get("name"), Boolean.TRUE.equals(param.get("shared")),
				owner instanceof Number ? Long.valueOf(((Number) owner).longValue()) : null));
	}

	@PutMapping("/cats/{id}")
	public ResponseEntity<?> updateCat(@RequestHeader(value = "X-Auth-Token", required = false) String token,
									   @PathVariable("id") Long id,
									   @RequestBody Map<String, Object> param) throws Exception {
		return ok(ledgerService.updateCat(token, id, (String) param.get("name")));
	}

	@DeleteMapping("/cats/{id}")
	public ResponseEntity<?> deleteCat(@RequestHeader(value = "X-Auth-Token", required = false) String token,
									   @PathVariable("id") Long id) throws Exception {
		return ok(ledgerService.deleteCat(token, id));
	}

	@PutMapping("/pays/{id}")
	public ResponseEntity<?> updatePay(@RequestHeader(value = "X-Auth-Token", required = false) String token,
									   @PathVariable("id") Long id,
									   @RequestBody Map<String, Object> param) throws Exception {
		return ok(ledgerService.updatePay(token, id, (String) param.get("name")));
	}

	@DeleteMapping("/pays/{id}")
	public ResponseEntity<?> deletePay(@RequestHeader(value = "X-Auth-Token", required = false) String token,
									   @PathVariable("id") Long id) throws Exception {
		return ok(ledgerService.deletePay(token, id));
	}

	// ───────────────────────── 한 달 예산 ─────────────────────────

	@GetMapping("/budget")
	public ResponseEntity<?> budget(@RequestHeader(value = "X-Auth-Token", required = false) String token) throws Exception {
		return ok(ledgerService.getBudget(token));
	}

	// 통째로 바꾸기: [{group, name, amount(원)}]
	@PutMapping("/budget")
	public ResponseEntity<?> saveBudget(@RequestHeader(value = "X-Auth-Token", required = false) String token,
										@RequestBody List<Map<String, Object>> list) throws Exception {
		return ok(ledgerService.saveBudget(token, list));
	}

	// ───────────────────────── 내역 ─────────────────────────

	// 한 달 내역: ?month=2026-11
	@GetMapping("/entries")
	public ResponseEntity<?> list(@RequestHeader(value = "X-Auth-Token", required = false) String token,
								  @RequestParam("month") String month) throws Exception {
		return ok(ledgerService.list(token, month));
	}

	@PostMapping("/entries")
	public ResponseEntity<?> create(@RequestHeader(value = "X-Auth-Token", required = false) String token,
									@RequestBody Map<String, Object> param) throws Exception {
		return ok(ledgerService.create(token, param));
	}

	@PostMapping("/entries/bulk")
	public ResponseEntity<?> createBulk(@RequestHeader(value = "X-Auth-Token", required = false) String token,
										@RequestBody List<Map<String, Object>> list) throws Exception {
		return ok(ledgerService.createBulk(token, list));
	}

	@PutMapping("/entries/{id}")
	public ResponseEntity<?> update(@RequestHeader(value = "X-Auth-Token", required = false) String token,
									@PathVariable("id") Long id, @RequestBody Map<String, Object> param) throws Exception {
		return ok(ledgerService.update(token, id, param));
	}

	@DeleteMapping("/entries/{id}")
	public ResponseEntity<?> delete(@RequestHeader(value = "X-Auth-Token", required = false) String token,
									@PathVariable("id") Long id) throws Exception {
		ledgerService.delete(token, id);
		return ok(null);
	}
}

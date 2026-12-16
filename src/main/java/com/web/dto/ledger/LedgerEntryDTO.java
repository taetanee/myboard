package com.web.dto.ledger;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

@Data
public class LedgerEntryDTO {

	private Long id;
	@JsonIgnore
	private Long bookIdx;
	private Long by;       // 적은 사람 (ledger_user.idx). 화면은 members 로 이름을 찾는다
	private String date;   // yyyy-MM-dd
	private Long amount;
	private String memo;
	private String kind;   // 구분
	private String catGroup; // 공동분류 묶음 = 한 달 예산의 묶음 (없으면 "")
	private String cat;    // 공동분류 항목 = 한 달 예산의 항목 (없으면 "")
	private String myCat;  // 개인분류 (없으면 "")
	private String pay;    // 결제수단 (없으면 "")
	private String note;   // 비고 (없으면 "")
}

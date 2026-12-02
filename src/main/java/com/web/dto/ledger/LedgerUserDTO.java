package com.web.dto.ledger;

import lombok.Data;

@Data
public class LedgerUserDTO {

	private Long idx;
	private String loginId;
	private String password;
	private String name;     // 가계부에 보일 이름
	private String color;    // #RRGGBB (빈 값이면 화면 기본 색)
	private Long bookIdx;    // 같이 쓰는 가계부
}

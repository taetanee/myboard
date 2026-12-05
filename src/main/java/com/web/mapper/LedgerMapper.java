package com.web.mapper;

import com.web.dto.ledger.LedgerEntryDTO;
import com.web.dto.ledger.LedgerUserDTO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

@Mapper
public interface LedgerMapper {

	// ── 계정 ──
	LedgerUserDTO findUserByLoginId(@Param("loginId") String loginId);

	LedgerUserDTO findUserByIdx(@Param("idx") Long idx);

	int existsLoginId(@Param("loginId") String loginId);

	int insertUser(LedgerUserDTO dto);

	int updateUserBook(@Param("idx") Long idx, @Param("bookIdx") Long bookIdx);

	int updateUserName(@Param("idx") Long idx, @Param("name") String name);

	int updateUserColor(@Param("idx") Long idx, @Param("color") String color);

	/** 같은 가계부를 쓰는 사람들: [{id, name, color}] 가입 순 */
	List<Map<String, Object>> listMembers(@Param("bookIdx") Long bookIdx);

	// ── 가계부 ──
	int insertBook(Map<String, Object> param); // invite_code → idx (useGeneratedKeys)

	Long findBookByInviteCode(@Param("inviteCode") String inviteCode);

	String findInviteCode(@Param("bookIdx") Long bookIdx);

	int existsInviteCode(@Param("inviteCode") String inviteCode);

	// 예전(혼자 쓰던) 내역을 그 사람 가계부로 묶는다
	int attachOrphanEntries(@Param("userIdx") Long userIdx, @Param("bookIdx") Long bookIdx);

	// ── 결제수단: 사람마다 따로 ──
	List<Map<String, Object>> listPays(@Param("userIdx") Long userIdx); // [{id, name}] 만든 순

	int countPayName(@Param("userIdx") Long userIdx, @Param("name") String name);

	int insertPay(Map<String, Object> param); // userIdx, name → idx

	int deletePay(@Param("userIdx") Long userIdx, @Param("id") Long id);

	// ── 한 달 예산: 가계부마다, 저장할 때 통째로 바꾼다 ──
	List<Map<String, Object>> listBudget(@Param("bookIdx") Long bookIdx); // [{group, name, amount}] 순서대로

	int deleteBudget(@Param("bookIdx") Long bookIdx);

	int insertBudget(@Param("bookIdx") Long bookIdx, @Param("list") List<Map<String, Object>> list); // list: group, name, amount, sort

	// ── 내역: 모두 book_idx 로 묶는다 (다른 가계부 내역은 못 건드림) ──
	List<LedgerEntryDTO> listEntries(@Param("bookIdx") Long bookIdx, @Param("from") String from, @Param("to") String to);

	List<String> distinctCategories(@Param("bookIdx") Long bookIdx);

	List<String> distinctPays(@Param("bookIdx") Long bookIdx);

	int insertEntry(LedgerEntryDTO dto);

	int updateEntry(LedgerEntryDTO dto);

	int deleteEntry(@Param("bookIdx") Long bookIdx, @Param("id") Long id);
}

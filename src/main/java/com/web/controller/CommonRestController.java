package com.web.controller;

import com.web.service.CommonService;
import io.swagger.annotations.Api;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@Api(tags="공통 컨트롤러")
@RestController
@Slf4j
public class CommonRestController {

    @Autowired
    private CommonService commonService;


    @PostMapping("/checkHealth")
    public ResponseEntity<?> checkHealth() {
        return ResponseEntity.ok(commonService.checkHealth());
    }

}

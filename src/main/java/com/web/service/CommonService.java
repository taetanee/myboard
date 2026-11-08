package com.web.service;

import com.web.mapper.CommonMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.HashMap;

@Service
@Slf4j
public class CommonService {

    @Autowired
    private CommonMapper commonMapper;


    public HashMap<String,String> checkHealth() {
        return commonMapper.checkHealth();
    }
}

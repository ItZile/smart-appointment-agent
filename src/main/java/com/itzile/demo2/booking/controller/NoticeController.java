package com.itzile.demo2.booking.controller;

import com.itzile.demo2.common.exception.BizException;
import com.itzile.demo2.common.result.R;
import com.itzile.demo2.common.result.ResultCode;
import com.itzile.demo2.infra.mq.AppointmentEvent;
import com.itzile.demo2.infra.mq.mapper.OutboxMapper;
import com.itzile.demo2.infra.security.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequiredArgsConstructor
public class NoticeController {
    private final OutboxMapper outbox;

    @GetMapping("/api/booking/notices")
    public R<List<OutboxMapper.Notice>> recent() {
        var user = UserContext.get();
        if (user == null || user.userId() == null) throw new BizException(ResultCode.UNAUTHORIZED);
        return R.ok(outbox.recent(user.userId(), AppointmentEvent.GROUP));
    }
}

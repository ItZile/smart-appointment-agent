package com.itzile.demo2.infra.mq;

import com.itzile.demo2.infra.mq.mapper.OutboxMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class NoticeWriter {
    private final OutboxMapper outbox;

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public void accept(AppointmentEvent event) {
        if (outbox.saveNotice(AppointmentEvent.GROUP,event) == 0
                && !outbox.recorded(AppointmentEvent.GROUP,event)) {
            throw new IllegalStateException("无法匹配预约事件 " + event.eventId());
        }
    }
}

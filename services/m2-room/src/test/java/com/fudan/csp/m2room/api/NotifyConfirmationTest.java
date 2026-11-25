package com.fudan.csp.m2room.api;

import com.fudan.csp.m2room.application.WorkflowEventDispatcher;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import static org.assertj.core.api.Assertions.assertThat;

class NotifyConfirmationTest extends CompleteWorkflowFixture {
    @Autowired WorkflowEventDispatcher dispatcher;

    @ParameterizedTest
    @CsvSource({"202,SENT", "200,SENT", "202,SCHEDULED", "200,SCHEDULED", "202,FAILED", "200,FAILED"})
    void req_m2_009_actualStringIdAndAcceptedStatusConfirmPersistentNotify(int httpStatus, String state) throws Exception {
        submit("string-message-id");
        notifyHttp = httpStatus; notifyState = state;
        assertThat(dispatcher.dispatchDue(NOW)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m2_event_outbox WHERE channel='NOTIFY' AND status='SENT'",
                Integer.class)).isEqualTo(2);
        assertThat(WRITES.stream().filter(w -> w.startsWith("notify:")).count()).isEqualTo(2);
        assertThat(dispatcher.dispatchDue(NOW.plusSeconds(3600))).isZero();
        assertThat(WRITES.stream().filter(w -> w.startsWith("notify:")).count()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m2_event_outbox WHERE status='DEAD'",
                Integer.class)).isZero();
    }

    @ParameterizedTest
    @CsvSource({"BLANK_ID", "WRONG_BIZ_KEY", "UNKNOWN_STATE", "CANCELLED", "UNDOCUMENTED_201"})
    void req_m2_009_invalidConfirmationKeepsNotifyPendingWithoutFalseSuccess(String invalid) throws Exception {
        submit("invalid-confirmation");
        switch (invalid) {
            case "BLANK_ID" -> notifyId = " ";
            case "WRONG_BIZ_KEY" -> notifyBiz = "another-business-event";
            case "UNKNOWN_STATE" -> notifyState = "SUCCESS";
            case "CANCELLED" -> notifyState = "CANCELLED";
            case "UNDOCUMENTED_201" -> notifyHttp = 201;
            default -> throw new IllegalArgumentException(invalid);
        }
        assertThat(dispatcher.dispatchDue(NOW)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m2_event_outbox WHERE channel='NOTIFY' AND status='PENDING'"
                + " AND attempts=1 AND last_error='EVENT_DELIVERY_UNAVAILABLE'", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM m2_event_outbox WHERE channel='NOTIFY' AND sent_at IS NOT NULL",
                Integer.class)).isZero();
    }
}

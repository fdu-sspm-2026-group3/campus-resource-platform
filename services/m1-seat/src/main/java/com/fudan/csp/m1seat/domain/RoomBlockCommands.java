package com.fudan.csp.m1seat.domain;

import java.time.Instant;

public final class RoomBlockCommands {
    private RoomBlockCommands() {}
    public enum Source { M2_APPROVAL, M3_MAINTENANCE }
    public record Block(long roomId,Instant timeFrom,Instant timeTo,Source source,String sourceRef,String reason,long requestedBy) {
        public Block {
            common(source,sourceRef,reason);
            if(roomId<1 || requestedBy<1 || (timeFrom==null)!=(timeTo==null)
                    || (timeFrom!=null && !timeFrom.isBefore(timeTo))) throw new IllegalArgumentException("非法阻断参数");
        }
    }
    public record Release(Source source,String sourceRef,String reason) {
        public Release { common(source,sourceRef,reason); }
    }
    private static void common(Source source,String ref,String reason) {
        if(source==null || ref==null || ref.isBlank() || ref.length()>64 || reason==null || reason.isBlank() || reason.length()>255)
            throw new IllegalArgumentException("非法来源或理由");
    }
}

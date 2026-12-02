package com.winlator.accessibility;

/** Local nonnegative integer selector; never forwards adjustment keys to the guest. */
final class NvdaQuickNumber {
    private NvdaQuickNumber() {}
    static int adjust(int value,String key) {
        int delta;
        switch(key) {
            case "up":delta=1;break;
            case "down":delta=-1;break;
            case "right":delta=10;break;
            case "left":delta=-10;break;
            default:delta=0;
        }
        return (int)Math.max(0L,Math.min((long)Integer.MAX_VALUE,(long)value+delta));
    }
}

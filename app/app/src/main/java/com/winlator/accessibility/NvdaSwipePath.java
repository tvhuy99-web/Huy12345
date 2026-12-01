package com.winlator.accessibility;

import java.util.ArrayList;

/** Classifies a complete one- or two-finger path without committing to an early pivot. */
final class NvdaSwipePath {
    private static final int MAX_POINTS = 512;
    private final ArrayList<float[]> points = new ArrayList<>();
    private boolean overflow;

    void reset() { points.clear(); overflow = false; }

    void add(float x, float y) { append(new float[]{x, y}); }

    void addPair(float x1, float y1, float x2, float y2) {
        append(new float[]{(x1+x2)*.5f, (y1+y2)*.5f, x1, y1, x2, y2});
    }

    private void append(float[] point) {
        if (overflow) return;
        if (!points.isEmpty() && java.util.Arrays.equals(points.get(points.size()-1), point)) return;
        if (points.size() >= MAX_POINTS) { overflow = true; return; }
        points.add(point);
    }

    private static String cardinal(float dx, float dy, float minimum, float axisRatio) {
        if (Math.abs(dx) >= minimum && Math.abs(dx) >= axisRatio*Math.abs(dy))
            return dx < 0 ? "left" : "right";
        if (Math.abs(dy) >= minimum && Math.abs(dy) >= axisRatio*Math.abs(dx))
            return dy < 0 ? "up" : "down";
        return null;
    }

    private static float along(String direction, float dx, float dy) {
        switch (direction) {
            case "up": return -dy;
            case "down": return dy;
            case "left": return -dx;
            default: return dx;
        }
    }

    private boolean fitsLeg(int from, int to, String direction, float distance, boolean turn) {
        float[] start = points.get(from), end = points.get(to);
        float dx = end[0]-start[0], dy = end[1]-start[1];
        float length = (float)Math.hypot(dx,dy);
        // A long rounded one-finger corner needs proportionally more room
        // than a short stroke. Retain the stricter two-finger agreement and
        // straight-stroke checks; do not accept a third substantial reversal.
        float deviation=distance*.75f;
        if(turn) deviation=Math.max(deviation,length*.28f);
        float peak = 0;
        for (int i=from+1; i<=to; i++) {
            float[] p = points.get(i);
            float x = p[0]-start[0], y = p[1]-start[1];
            float progress = along(direction,x,y);
            // Allow natural finger wobble and rounded corners, while still rejecting a real third leg.
            if (peak-progress > distance*.65f || progress < -distance*.65f
                    || Math.abs(dx*y-dy*x)/length > deviation) return false;
            peak = Math.max(peak,progress);
        }
        if (start.length == 6) {
            // Check both stable pointer traces, not just their centroid. A pinch
            // or two fingers moving in opposing directions must not invent a turn.
            for (int i=2; i<=4; i+=2) {
                float x = end[i]-start[i], y = end[i+1]-start[i+1];
                float progress = along(direction,x,y);
                float fingerLength = (float)Math.hypot(x,y);
                if (progress < distance*.25f || progress < fingerLength*.6f) return false;
                float fingerDeviation = turn ? Math.max(distance*.75f, fingerLength*.28f) : distance*.75f;
                float fingerPeak = 0;
                for (int j=from+1; j<=to; j++) {
                    float[] p = points.get(j);
                    float px=p[i]-start[i], py=p[i+1]-start[i+1];
                    float step=along(direction,px,py);
                    if (fingerPeak-step > distance*.65f || step < -distance*.65f
                            || Math.abs(x*py-y*px)/fingerLength > fingerDeviation) return false;
                    fingerPeak=Math.max(fingerPeak,step);
                }
            }
        }
        return true;
    }

    /** Bounded relative stroke shape, never screen coordinates or input text. */
    String relativeShape(float density) {
        if(points.isEmpty())return "empty";
        int last=points.size()-1, samples=Math.min(12,points.size());
        float[] start=points.get(0);
        StringBuilder out=new StringBuilder("samples=").append(points.size()).append("; relativeDp=");
        for(int i=0;i<samples;i++) {
            float[] point=points.get(samples==1?0:i*last/(samples-1));
            if(i>0)out.append('>');
            out.append(Math.round((point[0]-start[0])/density)).append(',').append(Math.round((point[1]-start[1])/density));
        }
        return out.toString();
    }

    String resolve(float distance, float axisRatio) {
        if (overflow || points.size()<2) return null;
        int last = points.size()-1;
        float[] start = points.get(0), end = points.get(last);
        String best = null;
        float score = 0;
        // Based on Abcd-huy's best-pivot approach, with additional checks on
        // each full leg to retain Winlator's rejection of three-leg gestures.
        float legMin = distance*.85f;
        for (int i=1; i<last; i++) {
            float[] pivot = points.get(i);
            float ax=pivot[0]-start[0], ay=pivot[1]-start[1];
            float bx=end[0]-pivot[0], by=end[1]-pivot[1];
            String first=cardinal(ax,ay,legMin,axisRatio), second=cardinal(bx,by,legMin,axisRatio);
            if (first==null || second==null || first.equals(second)) continue;
            float candidate = (float)Math.min(Math.hypot(ax,ay),Math.hypot(bx,by));
            if (candidate>score && fitsLeg(0,i,first,distance,true) && fitsLeg(i,last,second,distance,true)) {
                score=candidate;
                best=first+"_"+second;
            }
        }
        if (best!=null) return best;
        String straight=cardinal(end[0]-start[0],end[1]-start[1],distance,axisRatio);
        return straight!=null && fitsLeg(0,last,straight,distance,false) ? straight : null;
    }
}

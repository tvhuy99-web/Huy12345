package com.winlator.accessibility;


final class NvdaSwipePath {
    private static final int MAX_POINTS = 512;
    // Reuse trace storage between strokes, allocating only up to the longest path seen.
    private final float[][] samples=new float[MAX_POINTS][];
    private int size;
    private boolean overflow;

    void reset() { size=0; overflow=false; }

    void add(float x,float y) {append(x,y,0,0,0,0,2);}
    void addPair(float x1,float y1,float x2,float y2) {
        append((x1+x2)*.5f,(y1+y2)*.5f,x1,y1,x2,y2,6);
    }
    private void append(float x,float y,float x1,float y1,float x2,float y2,int width) {
        if(overflow)return;
        if(size>0) {
            float[] last=samples[size-1];
            if(last.length==width&&last[0]==x&&last[1]==y
                    &&(width==2||(last[2]==x1&&last[3]==y1&&last[4]==x2&&last[5]==y2)))return;
        }
        if(size==MAX_POINTS) {overflow=true;return;}
        float[] point=samples[size];
        if(point==null||point.length!=width)samples[size]=point=new float[width];
        size++;
        point[0]=x;point[1]=y;
        if(width==6) {point[2]=x1;point[3]=y1;point[4]=x2;point[5]=y2;}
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

    // Activation distance and accuracy are different constraints. A long stroke
    // can bow naturally even on the shortest preset. Keep the reversal check
    // independent, cap curvature and resolve intentional corners first.
    private static float tolerance(float length,float distance,boolean turn) {
        float drift=turn?length*.28f:Math.min(length*.12f,distance*2f);
        return Math.max(distance*.75f,drift);
    }

    private boolean fitsLeg(int from, int to, String direction, float distance, boolean turn) {
        float[] start = samples[from], end = samples[to];
        float dx = end[0]-start[0], dy = end[1]-start[1];
        float length = (float)Math.hypot(dx,dy);

        float deviation=tolerance(length,distance,turn);
        float peak = 0;
        for (int i=from+1; i<=to; i++) {
            float[] p = samples[i];
            float x = p[0]-start[0], y = p[1]-start[1];
            float progress = along(direction,x,y);

            if (peak-progress > distance*.65f || progress < -distance*.65f
                    || Math.abs(dx*y-dy*x)/length > deviation) return false;
            peak = Math.max(peak,progress);
        }
        if (start.length == 6) {

            for (int i=2; i<=4; i+=2) {
                float x = end[i]-start[i], y = end[i+1]-start[i+1];
                float progress = along(direction,x,y);
                float fingerLength = (float)Math.hypot(x,y);
                if (progress < distance*.25f || progress < fingerLength*.6f) return false;
                float fingerDeviation = tolerance(fingerLength,distance,turn);
                float fingerPeak = 0;
                for (int j=from+1; j<=to; j++) {
                    float[] p = samples[j];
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

    String relativeShape(float density) {
        if(size==0)return "empty";
        int last=size-1, count=Math.min(12,size);
        float[] start=samples[0];
        StringBuilder out=new StringBuilder("samples=").append(size).append("; relativeDp=");
        for(int i=0;i<count;i++) {
            float[] point=samples[count==1?0:i*last/(count-1)];
            if(i>0)out.append('>');
            out.append(Math.round((point[0]-start[0])/density)).append(',').append(Math.round((point[1]-start[1])/density));
        }
        return out.toString();
    }

    String resolve(float distance, float axisRatio) {
        if (overflow || size<2) return null;
        int last = size-1;
        float[] start = samples[0], end = samples[last];
        String best = null;
        float score = 0;

        float legMin = distance*.85f;
        for (int i=1; i<last; i++) {
            float[] pivot = samples[i];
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

package com.winlator.accessibility;

import com.winlator.accessibility.NvdaPlaybackCoordinator.Part;
import java.io.StringReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/** A small SSML and SAPI XML subset. Never open external documents or audio. */
final class NvdaGameMarkup extends DefaultHandler {
    private static final class Style {
        int rate,pitch,volume;
        boolean spell,muted;
        Style(int r,int p,int v,boolean s) { rate=r; pitch=p; volume=v; spell=s; }
    }
    private final List<Part> result=new ArrayList<>();
    private final ArrayDeque<Style> parents=new ArrayDeque<>();
    private final StringBuilder pending=new StringBuilder();
    private final String voice;
    private final Locale locale;
    private final boolean describe;
    private final int symbols,max;
    private Style style;
    private int silence;

    private NvdaGameMarkup(Style style,String voice,Locale locale,boolean describe,int symbols,int max) {
        this.style=style;this.voice=voice;this.locale=locale;
        this.describe=describe;this.symbols=symbols;this.max=max;
    }

    static List<Part> parse(String text,int rate,int pitch,int volume,String voice,Locale locale,
                            boolean spell,boolean describe,int symbols,boolean xml,int max) {
        NvdaGameMarkup handler=new NvdaGameMarkup(new Style(rate,pitch,volume,spell),voice,locale,describe,symbols,max);
        if(!xml) {
            handler.addText(text);
            return handler.result;
        }
        if(text.length()>16000 || text.contains("<!DOCTYPE") || text.contains("<!ENTITY"))return Collections.emptyList();
        try {
            String body=text.trim();
            if(body.startsWith("<?xml") && body.contains("?>"))body=body.substring(body.indexOf("?>")+2);
            SAXParserFactory factory=SAXParserFactory.newInstance();
            factory.setValidating(false);
            factory.newSAXParser().parse(new InputSource(new StringReader("<root>"+body+"</root>")),handler);
            return handler.result;
        } catch(Exception invalidMarkup) {
            return Collections.emptyList();
        }
    }
    @Override public InputSource resolveEntity(String publicId,String systemId) throws SAXException {
        throw new SAXException("External entity");
    }
    private void addText(String text) {
        String rendered=NvdaGameText.format(text,style.spell,describe,symbols,locale);
        for(String chunk:NvdaPlaybackCoordinator.chunks(rendered,max))
            result.add(new Part(chunk,style.rate,style.pitch,style.volume,voice,0));
    }
    private void flush() throws SAXException {
        String text=pending.toString().trim();
        pending.setLength(0);
        if(!text.isEmpty() && !style.muted)addText(text);
        if(result.size()>256)throw new SAXException("Too many parts");
    }
    private static int number(String raw,int fallback) {
        if(raw==null)return fallback;
        try {return Math.max(-10000,Math.min(10000,Integer.parseInt(raw.trim())));}
        catch(NumberFormatException bad) {return fallback;}
    }
    private static int clamp(double x) {return (int)Math.round(Math.max(0,Math.min(100,x)));}
    private static int prosody(String raw,int base,int scale) {
        if(raw==null)return base;
        switch(raw) {
            case "slow": case "low": case "soft": return clamp(base-scale/2.0);
            case "fast": case "high": case "loud": return clamp(base+scale/2.0);
            case "x-slow": case "x-low": case "x-soft": return clamp(base-scale);
            case "x-fast": case "x-high": case "x-loud": return clamp(base+scale);
            case "silent": return 0;
            default:
                if(!raw.endsWith("%"))return base;
                int percent=number(raw.substring(0,raw.length()-1),Integer.MIN_VALUE);
                if(percent==Integer.MIN_VALUE)return base;
                if(raw.startsWith("+") || raw.startsWith("-"))percent+=100;
                double ratio=Math.max(1,percent)/100.0;
                return scale==100?clamp(base*ratio):clamp(base+scale*Math.log(ratio)/Math.log(2));
        }
    }
    private static int duration(String raw,String strength) {
        if(raw==null) {
            if("none".equals(strength))return 0;
            if("weak".equals(strength) || "x-weak".equals(strength))return 100;
            if("strong".equals(strength) || "x-strong".equals(strength))return 500;
            return 250;
        }
        try {
            boolean seconds=raw.endsWith("s") && !raw.endsWith("ms");
            double ms=Double.parseDouble(raw.replaceFirst("m?s$",""))*(seconds?1000:1);
            return (int)Math.round(Math.max(0,Math.min(10000,ms)));
        } catch(NumberFormatException bad) {return 0;}
    }
    @Override public void startElement(String uri,String local,String tag,Attributes attrs) throws SAXException {
        if(parents.size()>=32)throw new SAXException("Too deeply nested");
        flush();
        Style parent=style;
        parents.push(parent);
        style=new Style(parent.rate,parent.pitch,parent.volume,parent.spell);
        if(parent.muted) {style.muted=true;return;}
        switch(tag.toLowerCase(Locale.ROOT)) {
            case "break": case "silence":
                String time=attrs.getValue("time");
                int ms=duration(time!=null?time:attrs.getValue("msec"),attrs.getValue("strength"));
                if((silence+=ms)>30000)throw new SAXException("Excessive silence");
                if(ms>0)result.add(new Part("",style.rate,style.pitch,style.volume,voice,ms));
                break;
            case "prosody":
                style.rate=prosody(attrs.getValue("rate"),style.rate,25);
                style.pitch=prosody(attrs.getValue("pitch"),style.pitch,50);
                style.volume=prosody(attrs.getValue("volume"),style.volume,100);
                break;
            case "rate": case "pitch":
                boolean rate=tag.equalsIgnoreCase("rate");
                int value=attrs.getValue("absspeed")!=null?50+number(attrs.getValue("absspeed"),0)*5:
                    attrs.getValue("absmiddle")!=null?50+number(attrs.getValue("absmiddle"),0)*5:
                    (rate?style.rate:style.pitch)+number(attrs.getValue(rate?"speed":"middle"),0)*5;
                if(rate)style.rate=clamp(value);else style.pitch=clamp(value);
                break;
            case "volume":style.volume=clamp(number(attrs.getValue("level"),style.volume));break;
            case "spell": style.spell=true;break;
            case "say-as":
                String format=attrs.getValue("interpret-as");
                if("characters".equals(format)||"spell-out".equals(format)||"digits".equals(format))style.spell=true;
                break;
            case "sub":
                String alias=attrs.getValue("alias");
                if(alias!=null) {addText(alias);style.muted=true;}
                break;
            case "metadata": case "desc":style.muted=true;break;
            default:break;
        }
    }
    @Override public void characters(char[] chars,int start,int length) {
        if(!style.muted)pending.append(chars,start,length);
    }
    @Override public void endElement(String uri,String local,String tag) throws SAXException {
        flush();
        style=parents.pop();
    }
}

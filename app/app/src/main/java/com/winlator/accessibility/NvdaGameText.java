package com.winlator.accessibility;

import java.text.Normalizer;
import java.util.Locale;

/** Spoken forms of common game controls, coordinates and inventory symbols. */
final class NvdaGameText {
    private static final String SYMBOLS="+-=<>/%@#*&|\\_^~$!?.,:;()[]{}'\""+(char)96;
    private static final String[] VI={
        "cộng","trừ","bằng","nhỏ hơn","lớn hơn","gạch chéo","phần trăm","a còng","thăng","sao",
        "và","gạch đứng","gạch chéo ngược","gạch dưới","mũ","ngã","đô la","chấm than","chấm hỏi",
        "chấm","phẩy","hai chấm","chấm phẩy","mở ngoặc","đóng ngoặc","mở ngoặc vuông","đóng ngoặc vuông",
        "mở ngoặc nhọn","đóng ngoặc nhọn","nháy đơn","nháy kép","dấu huyền"
    };
    private static final String[] EN={
        "plus","minus","equals","less than","greater than","slash","percent","at","hash","star",
        "and","vertical bar","backslash","underscore","caret","tilde","dollar","exclamation","question mark",
        "period","comma","colon","semicolon","left parenthesis","right parenthesis","left bracket","right bracket",
        "left brace","right brace","single quote","double quote","backtick"
    };
    private static final String[] PHONETIC=("Alfa Bravo Charlie Delta Echo Foxtrot Golf Hotel India Juliett Kilo Lima Mike "+
            "November Oscar Papa Quebec Romeo Sierra Tango Uniform Victor Whiskey X-ray Yankee Zulu").split(" ");

    static String format(String text,boolean spell,boolean describe,int symbols,Locale locale) {
        if(!spell && symbols<100)return text;
        String lang=locale.getLanguage();
        String[] names="vi".equals(lang)?VI:"en".equals(lang)?EN:null;
        if(!spell && names==null)return text;
        if(spell)text=Normalizer.normalize(text,Normalizer.Form.NFC);
        StringBuilder out=new StringBuilder();
        for(int i=0;i<text.length();) {
            int cp=text.codePointAt(i);
            i+=Character.charCount(cp);
            int index=SYMBOLS.indexOf(cp);
            int level=index<10?100:index<19?200:300;
            String name=null;
            if(index>=0 && names!=null && (spell || symbols>=level))name=names[index];
            if(spell && Character.isWhitespace(cp) && names!=null)name=names==VI?"khoảng trắng":"space";
            if(spell && describe && ((cp>='A' && cp<='Z') || (cp>='a' && cp<='z')))
                name=PHONETIC[Character.toUpperCase(cp)-'A'];
            if(spell && out.length()>0 && Character.getType(cp)!=Character.NON_SPACING_MARK)out.append(' ');
            if(name==null)out.appendCodePoint(cp);
            else {
                if(!spell && out.length()>0 && out.charAt(out.length()-1)!=' ')out.append(' ');
                out.append(name);
                if(!spell && i<text.length() && text.charAt(i)!=' ')out.append(' ');
            }
        }
        return out.toString();
    }
}

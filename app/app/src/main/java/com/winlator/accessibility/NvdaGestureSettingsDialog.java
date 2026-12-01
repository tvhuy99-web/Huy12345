package com.winlator.accessibility;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.text.InputType;
import android.widget.*;
import androidx.core.content.FileProvider;
import com.winlator.MainActivity;
import com.winlator.R;
import com.winlator.XServerDisplayActivity;
import com.winlator.container.Container;
import com.winlator.core.Callback;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Compact Android settings, accessible with TalkBack before entering the environment. */
public final class NvdaGestureSettingsDialog {
    private final Context context;
    private final Container container;
    private NvdaGestureBindings bindings;
    private final List<String> ids=NvdaGestureBindings.gestures();
    private ArrayAdapter<String> adapter;
    private final boolean notesEditable;
    public NvdaGestureSettingsDialog(Context context,Container container) {
        this.context=context;this.container=container;bindings=new NvdaGestureBindings(container.getExtra(NvdaGestureBindings.EXTRA));
        notesEditable=!(context instanceof XServerDisplayActivity);
    }
    public void show() {
        ListView list=new ListView(context);list.setId(android.R.id.list);adapter=new ArrayAdapter<>(context,android.R.layout.simple_list_item_1,new ArrayList<>());
        list.setAdapter(adapter);reload();refresh();
        list.setOnItemClickListener((parent,view,position,id)->{
            if(position<ids.size())choose(ids.get(position));
            else showFileMenu();
        });
        if(notesEditable)list.setOnItemLongClickListener((parent,view,position,id)->{
            if(position>=ids.size())return false;
            editNote(ids.get(position));return true;
        });
        AlertDialog dialog=new AlertDialog.Builder(context).setTitle(R.string.gestures).setView(list)
            .setNegativeButton(R.string.nvda_gesture_close,null).setNeutralButton(R.string.nvda_gesture_reset,null).create();
        dialog.setOnShowListener(v->dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(b->
            new AlertDialog.Builder(context).setMessage(notesEditable?R.string.nvda_gesture_reset_notes_question:R.string.nvda_gesture_reset_question)
                .setPositiveButton(android.R.string.ok,(d,w)->{reload();if(notesEditable)bindings.reset();else bindings.resetMappings();save();})
                .setNegativeButton(android.R.string.cancel,null).show()));
        dialog.show();
    }
    private void refresh() {
        adapter.clear();
        for(String id:ids)adapter.add(bindings.entryLabel(id));
        adapter.add(context.getString(R.string.nvda_gesture_import_export));
        adapter.notifyDataSetChanged();
    }
    private void reload() {bindings=new NvdaGestureBindings(container.getExtra(NvdaGestureBindings.EXTRA));}
    private void save() {
        container.putExtra(NvdaGestureBindings.EXTRA,bindings.json());container.saveData();refresh();
        NvdaDiagnosticLog.record("gesture.profile.saved","container="+container.id+"; boardOpeners="+bindings.boardOpeners());
    }
    private void setMapping(String id,String action) {
        // Apply an individual edit to the current profile, not a snapshot
        // captured when an older dialog was opened.
        reload();bindings.set(id,action);save();
        NvdaDiagnosticLog.record("gesture.mapping.saved","container="+container.id+"; gesture="+id
            +"; action="+(action.startsWith("key:")?"custom":action));
    }
    private void setNote(String id,String note) {reload();bindings.setNote(id,note);save();}
    private void editNote(String id) {
        if(!notesEditable)return;
        reload();
        EditText input=new EditText(context);input.setId(android.R.id.edit);input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(NvdaGestureBindings.MAX_NOTE_LENGTH)});
        input.setHint(R.string.nvda_gesture_note);input.setText(bindings.note(id));
        input.setSelection(input.length());
        FrameLayout box=new FrameLayout(context);int padding=Math.round(20*context.getResources().getDisplayMetrics().density);
        box.setPadding(padding,0,padding,0);box.addView(input,new FrameLayout.LayoutParams(-1,-2));
        AlertDialog dialog=new AlertDialog.Builder(context).setTitle(R.string.nvda_gesture_note)
            .setMessage(NvdaGestureBindings.gestureLabel(id)+", "+NvdaGestureBindings.actionLabel(bindings.action(id)))
            .setView(box).setPositiveButton(R.string.nvda_gesture_save,(d,w)->setNote(id,input.getText().toString()))
            .setNeutralButton(R.string.nvda_gesture_note_remove,(d,w)->setNote(id,""))
            .setNegativeButton(android.R.string.cancel,null).create();
        dialog.show();input.requestFocus();
    }
    private void choose(String id) {
        reload();
        String[] values=NvdaGestureBindings.ACTIONS;String[] names=new String[values.length];int selected=-1;
        for(int i=0;i<values.length;i++) {names[i]=NvdaGestureBindings.actionLabel(values[i]);if(bindings.action(id).equals(values[i]))selected=i;}
        new AlertDialog.Builder(context).setTitle(NvdaGestureBindings.gestureLabel(id))
            .setSingleChoiceItems(names,selected,(d,index)->{setMapping(id,values[index]);d.dismiss();})
            .setNeutralButton(R.string.nvda_gesture_custom,(d,w)->custom(id))
            .setNegativeButton(android.R.string.cancel,null).show();
    }
    private void custom(String id) {
        EditText input=new EditText(context);input.setId(android.R.id.edit);input.setSingleLine(true);input.setHint("Ctrl+C");
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        String current=bindings.action(id);if(current.startsWith("key:"))input.setText(current.substring(4));
        FrameLayout box=new FrameLayout(context);int padding=Math.round(20*context.getResources().getDisplayMetrics().density);
        box.setPadding(padding,0,padding,0);box.addView(input,new FrameLayout.LayoutParams(-1,-2));
        AlertDialog dialog=new AlertDialog.Builder(context).setTitle(R.string.nvda_gesture_custom).setView(box)
            .setPositiveButton(R.string.nvda_gesture_save,null).setNegativeButton(android.R.string.cancel,null).create();
        dialog.setOnShowListener(v->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(b->{
            try {setMapping(id,"key:"+NvdaShortcut.parse(input.getText().toString()).display());dialog.dismiss();}
            catch(IllegalArgumentException e) {input.setError(context.getString(R.string.nvda_gesture_invalid_shortcut));}
        }));dialog.show();input.requestFocus();
    }
    private void showFileMenu() {
        String[] items={context.getString(R.string.nvda_gesture_export_file),context.getString(R.string.nvda_gesture_import_file)};
        new AlertDialog.Builder(context).setTitle(R.string.nvda_gesture_import_export)
            .setItems(items,(d,which)->{if(which==0)exportProfile();else importProfile();})
            .setNegativeButton(android.R.string.cancel,null).show();
    }
    private void exportProfile() {
        try {
            reload();
            File file=writeProfileFile(context,container,bindings);
            Uri uri=FileProvider.getUriForFile(context,context.getPackageName()+".FileProvider",file);
            Intent send=new Intent(Intent.ACTION_SEND).setType("application/json").putExtra(Intent.EXTRA_STREAM,uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(ClipData.newRawUri(file.getName(),uri));
            Intent chooser=Intent.createChooser(send,context.getString(R.string.nvda_gesture_export_file));
            if(!(context instanceof Activity))chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(chooser);
        } catch(Exception e) {
            Toast.makeText(context,R.string.nvda_gesture_export_failed,Toast.LENGTH_SHORT).show();
        }
    }
    private void importProfile() {
        Callback<Uri> callback=uri->{
            if(uri==null)return;
            if(importFromUri(uri))Toast.makeText(context,notesEditable?R.string.nvda_gesture_import_success:R.string.nvda_gesture_import_mappings_only,Toast.LENGTH_SHORT).show();
            else Toast.makeText(context,R.string.nvda_gesture_import_failed,Toast.LENGTH_SHORT).show();
        };
        if(context instanceof MainActivity) {
            ((MainActivity)context).setOpenFileCallback(callback);
        } else if(context instanceof XServerDisplayActivity) {
            ((XServerDisplayActivity)context).setOpenFileCallback(callback);
        } else {
            Toast.makeText(context,R.string.nvda_gesture_import_failed,Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES,new String[]{"application/json","text/plain","application/octet-stream"});
        ((Activity)context).startActivityForResult(intent,MainActivity.OPEN_FILE_REQUEST_CODE);
    }
    boolean importFromUri(Uri uri) {
        try(InputStream in=context.getContentResolver().openInputStream(uri)) {
            if(in==null)return false;
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            byte[] buf=new byte[4096];int n,total=0;
            while((n=in.read(buf))>0) {
                total+=n;
                if(total>65536)return false;
                out.write(buf,0,n);
            }
            NvdaGestureBindings imported=NvdaGestureBindings.parseStrict(out.toString(StandardCharsets.UTF_8.name()));
            if(!notesEditable) {reload();imported.keepNotesFrom(bindings);}
            bindings=imported;
            save();
            return true;
        } catch(Exception e) {
            return false;
        }
    }
    static File writeProfileFile(Context context,Container container,NvdaGestureBindings bindings) throws IOException {
        File dir=new File(context.getFilesDir(),"diagnostics");
        if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("Cannot create export folder");
        String rawName=container!=null&&container.getName()!=null?container.getName().trim():"winlator";
        String safe=rawName.replaceAll("[^a-zA-Z0-9._-]+","-").replaceAll("^-+|-+$","");
        if(safe.isEmpty())safe="winlator";
        File file=new File(dir,"cu-chi-"+safe+".json");
        try(Writer writer=new OutputStreamWriter(new FileOutputStream(file),StandardCharsets.UTF_8)) {
            writer.write(bindings.prettyJson());
        }
        return file;
    }
}

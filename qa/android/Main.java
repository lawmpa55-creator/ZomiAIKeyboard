package com.zomiai.qatarget;
import android.app.Activity;
import android.os.Bundle;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.text.InputType;
import android.view.inputmethod.InputMethodManager;
public class Main extends Activity {
 @Override public void onCreate(Bundle b) {
  super.onCreate(b);
  LinearLayout panel = new LinearLayout(this);
  panel.setOrientation(LinearLayout.VERTICAL);
  panel.setPadding(25,35,25,0);
  EditText field=new EditText(this);
  field.setHint("Keyboard QA text field");
  field.setTextSize(24);
  field.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
  panel.addView(field);
  setContentView(panel);
  field.requestFocus();
  field.postDelayed(()->((InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(field,InputMethodManager.SHOW_IMPLICIT),850);
 }
}

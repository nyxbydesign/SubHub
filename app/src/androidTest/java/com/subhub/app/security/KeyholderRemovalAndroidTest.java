package com.subhub.app.security;

import android.content.*;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.subhub.app.MainActivity;
import com.subhub.app.R;
import org.junit.*;
import org.junit.runner.RunWith;
import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.*;
import static androidx.test.espresso.matcher.ViewMatchers.*;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class KeyholderRemovalAndroidTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    @Test public void meetDismissesHomeNotePersistently() {
        context.getSharedPreferences("subhub_home",0).edit().remove("keyholder_intro_dismissed").commit();
        try(ActivityScenario<MainActivity> home=ActivityScenario.launch(new Intent(context,MainActivity.class).setAction(Intent.ACTION_MAIN))) {
            home.onActivity(a->{if("PERMISSIONS".equals(a.findViewById(R.id.global_notice_host).getTag()))a.findViewById(R.id.global_notice_dismiss).performClick();});
            onView(withId(R.id.global_notice_action)).perform(scrollTo(),click());
            assertTrue(context.getSharedPreferences("subhub_home",0).getBoolean("keyholder_intro_dismissed",false));
            androidx.test.espresso.Espresso.pressBack(); home.recreate();
            home.onActivity(a->assertEquals(android.view.View.GONE,a.findViewById(R.id.global_notice_host).getVisibility()));
        } finally { context.getSharedPreferences("subhub_home",0).edit().remove("keyholder_intro_dismissed").commit(); }
    }
}

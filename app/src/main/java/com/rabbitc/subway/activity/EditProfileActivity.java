package com.rabbitc.subway.activity;

import android.annotation.SuppressLint;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.widget.ImageView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.textfield.TextInputEditText;
import com.rabbitc.subway.R;
import com.rabbitc.subway.utils.ProfileStore;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 编辑资料：选择头像并修改昵称，保存到 SharedPreferences。
 * 主页面标题栏与右滑菜单读取同一份数据。
 */
public class EditProfileActivity extends AppCompatActivity {

    private ImageView imgAvatar;
    private TextInputEditText etName;
    private Uri selectedAvatar;

    private final ActivityResultLauncher<String> avatarPicker =
            registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
                if (uri != null) {
                    selectedAvatar = uri;
                    applyAvatar();
                }
            });

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    @SuppressLint("SetTextI18n")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_edit_profile);

        imgAvatar = findViewById(R.id.imgEditAvatar);
        etName = findViewById(R.id.etProfileName);
        MaterialButton btnSave = findViewById(R.id.btnSaveProfile);

        findViewById(R.id.backBtn).setOnClickListener(v -> finish());
        // 从内部存储文件恢复头像（不再用相册临时 URI）
        Bitmap savedAvatar = ProfileStore.loadAvatar(this);
        if (savedAvatar != null) {
            imgAvatar.setImageBitmap(savedAvatar);
        }
        etName.setText(ProfileStore.getName(this));

        imgAvatar.setOnClickListener(v -> avatarPicker.launch("image/*"));
        btnSave.setOnClickListener(v -> saveProfile());
    }

    /**
     * 加载并应用头像。
     */
    private void applyAvatar() {
        if (selectedAvatar != null) {
            imgAvatar.setImageURI(selectedAvatar);
        }
    }

    /**
     * 保存个人档案。
     */
    private void saveProfile() {
        String name = etName.getText() == null ? "" : etName.getText().toString();
        if (name.isEmpty()) {
            etName.setError("昵称不能为空");
            return;
        }
        ProfileStore.save(this, name, selectedAvatar);
        Toast.makeText(this, "已保存 " + new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
                .format(new Date()), Toast.LENGTH_SHORT).show();
        finish();
    }
}

package app.clearsms.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.clearsms.domain.model.Category
import app.clearsms.ui.theme.ClearSmsTheme

/** Color-coded tonal badge showing a message's category under the sender name. */
@Composable
fun CategoryBadge(
    category: Category,
    modifier: Modifier = Modifier,
) {
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val (container, content) =
        when (category) {
            Category.PERSONAL ->
                if (isDark) {
                    androidx.compose.ui.graphics.Color(0xFF2E1E52) to androidx.compose.ui.graphics.Color(0xFFD4BBFF)
                } else {
                    androidx.compose.ui.graphics.Color(0xFFEDE9FE) to androidx.compose.ui.graphics.Color(0xFF5B21B6)
                }

            Category.IMPORTANT ->
                if (isDark) {
                    androidx.compose.ui.graphics.Color(0xFF173A8A) to androidx.compose.ui.graphics.Color(0xFFDBEAFE)
                } else {
                    androidx.compose.ui.graphics.Color(0xFFDBEAFE) to androidx.compose.ui.graphics.Color(0xFF1D4ED8)
                }

            Category.OTP ->
                if (isDark) {
                    androidx.compose.ui.graphics.Color(0xFF452E0A) to androidx.compose.ui.graphics.Color(0xFFFDE68A)
                } else {
                    androidx.compose.ui.graphics.Color(0xFFFEF3C7) to androidx.compose.ui.graphics.Color(0xFFB45309)
                }

            Category.PROMOTIONAL ->
                if (isDark) {
                    androidx.compose.ui.graphics.Color(0xFF4A2112) to androidx.compose.ui.graphics.Color(0xFFFED7AA)
                } else {
                    androidx.compose.ui.graphics.Color(0xFFFFEDD5) to androidx.compose.ui.graphics.Color(0xFFC2410C)
                }

            Category.SPAM ->
                if (isDark) {
                    androidx.compose.ui.graphics.Color(0xFF4C1424) to androidx.compose.ui.graphics.Color(0xFFFECDD3)
                } else {
                    androidx.compose.ui.graphics.Color(0xFFFFE4E6) to androidx.compose.ui.graphics.Color(0xFFBE123C)
                }

            Category.UNKNOWN ->
                MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        }
    Text(
        text = category.displayName(),
        style = MaterialTheme.typography.labelSmall,
        color = content,
        modifier =
            modifier
                .clip(RoundedCornerShape(8.dp))
                .background(container)
                .padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

@Preview
@Composable
private fun CategoryBadgePreview() {
    ClearSmsTheme {
        CategoryBadge(category = Category.IMPORTANT)
    }
}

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
            Category.PERSONAL -> app.clearsms.ui.theme.PostBoxCategoryColors.personal(isDark).let { it.container to it.content }
            Category.IMPORTANT -> app.clearsms.ui.theme.PostBoxCategoryColors.important(isDark).let { it.container to it.content }
            Category.OTP -> app.clearsms.ui.theme.PostBoxCategoryColors.otp(isDark).let { it.container to it.content }
            Category.PROMOTIONAL -> app.clearsms.ui.theme.PostBoxCategoryColors.promotional(isDark).let { it.container to it.content }
            Category.SPAM -> app.clearsms.ui.theme.PostBoxCategoryColors.spam(isDark).let { it.container to it.content }
            Category.UNKNOWN -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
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

package com.imashnake.animite.explore.searchbar

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.imashnake.animite.explore.R

private val COLLAPSED_LOADING_RING_SIZE = 42.dp
private val COLLAPSED_LOADING_STROKE = 2.5.dp
private val EXPANDED_LOADING_SIZE = 18.dp
private val EXPANDED_LOADING_STROKE = 2.dp

/**
 * A Floating Action Button-esque collapsible search bar. When collapsed, it displays a search icon
 * (with an animated progress ring while [isSearching] is true). Expanding it reveals a text field
 * with minimize, search submit, and clear buttons, preserving entered text across minimize/expand
 * cycles until explicitly cleared.
 *
 * @param isExpanded Whether the search FAB is currently "expanded".
 * @param isSearching Whether any search API call is currently active.
 * @param onExpand Called when the collapsed search icon is tapped.
 * @param query Current preserved draft search query string.
 * @param onQueryChange Called when the user edits the query text (without triggering search).
 * @param onSubmit Called when the user taps Search or the keyboard Search action.
 * @param onMinimize Called when the bar should collapse without clearing [query].
 * @param onClear Called when the user explicitly clears [query] via the cross button.
 * @param modifier [Modifier].
 */
@Composable
fun SearchFab(
    isExpanded: Boolean,
    isSearching: Boolean = false,
    onExpand: () -> Unit,
    query: String,
    onQueryChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onMinimize: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier,
        shape = CircleShape
    ) {
        AnimatedContent(targetState = isExpanded, label = "expand_search_fab") { targetExpanded ->
            if (targetExpanded) {
                ExpandedSearchBarContent(
                    query = query,
                    isSearching = isSearching,
                    collapse = onMinimize,
                    clearText = onClear,
                    searchText = onQueryChange,
                    submit = onSubmit,
                )
            } else {
                CollapsedSearchBarContent(
                    expand = onExpand,
                    isSearching = isSearching,
                    modifier = Modifier.size(dimensionResource(R.dimen.search_bar_height)),
                )
            }
        }
    }
}

@Composable
internal fun CollapsedSearchBarContent(
    expand: () -> Unit,
    isSearching: Boolean = false,
    modifier: Modifier = Modifier,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.clickable(onClick = expand),
    ) {
        AnimatedVisibility(
            visible = isSearching,
            enter = fadeIn() + scaleIn(),
            exit = fadeOut() + scaleOut(),
        ) {
            CircularProgressIndicator(
                color = LocalContentColor.current,
                strokeWidth = COLLAPSED_LOADING_STROKE,
                modifier = Modifier.size(COLLAPSED_LOADING_RING_SIZE),
            )
        }
        Icon(
            imageVector = ImageVector.vectorResource(R.drawable.search),
            contentDescription = stringResource(R.string.quick_search),
            modifier = Modifier.padding(dimensionResource(R.dimen.search_bar_icon_padding)),
        )
    }
}

@Composable
internal fun ExpandedSearchBarContent(
    query: String,
    isSearching: Boolean = false,
    collapse: () -> Unit,
    clearText: () -> Unit,
    searchText: (String) -> Unit,
    submit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    LaunchedEffect(focusRequester) {
        focusRequester.requestFocus()
    }

    var textFieldValue by remember {
        mutableStateOf(TextFieldValue(text = query, selection = TextRange(query.length)))
    }
    LaunchedEffect(query) {
        if (textFieldValue.text != query) {
            textFieldValue = TextFieldValue(text = query, selection = TextRange(query.length))
        }
    }

    TextField(
        value = textFieldValue,
        onValueChange = { updated ->
            textFieldValue = updated
            searchText(updated.text)
        },
        modifier = modifier.focusRequester(focusRequester),
        textStyle = MaterialTheme.typography.labelLarge,
        placeholder = {
            Text(
                text = stringResource(R.string.quick_search),
                style = MaterialTheme.typography.labelLarge
            )
        },
        singleLine = true,
        colors = searchTextFieldColors(),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(
            onSearch = {
                keyboardController?.hide()
                submit()
            }
        ),
        leadingIcon = {
            IconButton(
                onClick = {
                    keyboardController?.hide()
                    collapse()
                },
                modifier = Modifier.size(dimensionResource(R.dimen.search_icon_size))
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = "Minimize search bar"
                )
            }
        },
        trailingIcon = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(end = 6.dp),
            ) {
                IconButton(
                    enabled = textFieldValue.text.isNotBlank(),
                    onClick = {
                        keyboardController?.hide()
                        submit()
                    },
                    modifier = Modifier.size(dimensionResource(R.dimen.search_icon_size))
                ) {
                    AnimatedContent(
                        targetState = isSearching,
                        label = "fab_search_indicator",
                    ) { searching ->
                        if (searching) {
                            CircularProgressIndicator(
                                color = LocalContentColor.current,
                                strokeWidth = EXPANDED_LOADING_STROKE,
                                modifier = Modifier.size(EXPANDED_LOADING_SIZE),
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Search,
                                contentDescription = "Search"
                            )
                        }
                    }
                }
                IconButton(
                    onClick = {
                        if (textFieldValue.text.isEmpty()) {
                            keyboardController?.hide()
                            collapse()
                        } else {
                            textFieldValue = TextFieldValue("")
                            clearText()
                        }
                    },
                    modifier = Modifier.size(dimensionResource(R.dimen.search_icon_size))
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Clear search text"
                    )
                }
            }
        }
    )

    BackHandler {
        keyboardController?.hide()
        collapse()
    }
}

/**
 * Returns transparent [TextFieldColors] styled for the collapsible search input bar.
 */
@Composable
fun searchTextFieldColors(
    contentColor: Color = LocalContentColor.current
): TextFieldColors {
    return TextFieldDefaults.colors(
        unfocusedTextColor = contentColor,
        focusedTextColor = contentColor,
        focusedContainerColor = Color.Transparent,
        unfocusedContainerColor = Color.Transparent,
        disabledContainerColor = Color.Transparent,
        cursorColor = contentColor,
        selectionColors = TextSelectionColors(
            handleColor = contentColor,
            backgroundColor = contentColor.copy(alpha = 0.3f)
        ),
        focusedIndicatorColor = Color.Transparent,
        unfocusedIndicatorColor = Color.Transparent,
        focusedLeadingIconColor = contentColor,
        unfocusedLeadingIconColor = contentColor,
        focusedTrailingIconColor = contentColor,
        unfocusedTrailingIconColor = contentColor,
        disabledTrailingIconColor = contentColor.copy(alpha = 0.4f),
        unfocusedPlaceholderColor = contentColor.copy(alpha = 0.5f),
        focusedPlaceholderColor = contentColor.copy(alpha = 0.5f),
    )
}

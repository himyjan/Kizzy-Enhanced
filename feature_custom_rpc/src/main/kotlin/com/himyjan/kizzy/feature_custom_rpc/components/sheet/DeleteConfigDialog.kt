/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * DeleteConfigDialog.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_custom_rpc.components.sheet
import androidx.compose.ui.graphics.vector.ImageVector
import com.himyjan.kizzy.resources.R
import androidx.compose.ui.res.vectorResource

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import com.himyjan.kizzy.ui.frosted.components.FrostedAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.ui.components.dialog.MultiChoiceItem
import java.io.File

@Composable
fun DeleteConfigDialog(
    onDismiss: () -> Unit,
    onFilesDeleted: (String) -> Unit
) {
    val configs: MutableState<List<String>> = remember {
        mutableStateOf(listOf())
    }
    val context = LocalContext.current
    val resources = LocalResources.current
    val dir = context.dir()
    dir.mkdirs()

    FrostedAlertDialog(
        onDismissRequest = { onDismiss() },
        confirmButton = {
            Button(
                onClick = {
                    onDismiss()
                    configs.value.forEach {
                        File("$dir/$it").deleteRecursively()
                        onFilesDeleted(
                            resources.getString(
                                R.string.delete_config_successfully_toast,
                                it.dropLast(5)
                            )
                        )
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                )
            ) {
                Icon(
                    imageVector = ImageVector.vectorResource(R.drawable.ic_delete_forever),
                    contentDescription = null,
                    modifier = Modifier.padding(end = 2.dp),
                    tint = MaterialTheme.colorScheme.error
                )
                Text(text = stringResource(R.string.delete))
            }
        },
        title = { Text(text = stringResource(id = R.string.delete_configs)) },
        text = {
            LazyColumn {
                val files = dir.list(FILE_FILTER)
                files?.let {
                    items(files.size) { item ->
                        MultiChoiceItem(
                            text = files[item].dropLast(5),
                            checked = configs.value.contains(files[item])
                        ) {
                            val newList = configs.value.toMutableList()
                            if (newList.contains(files[item])) newList.remove(files[item])
                            else newList += files[item]
                            configs.value = newList
                        }
                    }
                }
            }
        }
    )
}

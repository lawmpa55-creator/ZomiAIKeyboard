/*
* Copyright (C) 2011 The Android Open Source Project
* modified
* SPDX-License-Identifier: Apache-2.0 AND GPL-3.0-only
*/
package helium314.keyboard.latin.dictionary

import android.content.Context
import helium314.keyboard.latin.RichInputMethodManager
import helium314.keyboard.latin.common.LocaleUtils
import helium314.keyboard.latin.makedict.DictIO
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.Log
import java.io.File
import java.util.LinkedList
import java.util.Locale

object DictionaryFactory {
    /**
     * Initializes a main dictionary collection for a locale.
     * Uses all dictionaries in cache folder for locale, and adds built-in
     * dictionaries of matching locales if type is not already in cache folder.
     *
     * @return an initialized instance of DictionaryCollection
     */
    // todo:
    //  expose the weight so users can adjust dictionary "importance" (useful for addons like emoji dict)
    //  allow users to block certain dictionaries (not sure how this should work exactly)
    fun createMainDictionaryCollection(context: Context, locale: Locale, useEmojiDict: Boolean): DictionaryCollection {
        val dicts = getMainDictsForLocale(context, locale, useEmojiDict)
        return DictionaryCollection(Dictionary.TYPE_MAIN, locale, dicts, FloatArray(dicts.size) { 1f })
    }

    fun createEmojiDictionaryCollection(context: Context, locale: Locale, otherLocales: Collection<Locale>): DictionaryCollection? {
        val locales = listOf(locale) + otherLocales
        val dicts = locales.mapNotNull { locale ->
            DictionaryInfoUtils.getCachedDictForLocaleAndType(locale, Dictionary.TYPE_EMOJI, context)
                ?.let { getDictionary(it, locale) }
        }
        return if (dicts.isEmpty()) null
        else DictionaryCollection(Dictionary.TYPE_EMOJI, locale, dicts, FloatArray(dicts.size) { 1f })
    }

    fun getMainDictsForLocale(context: Context, locale: Locale, useEmojiDict: Boolean): List<Dictionary> {
        val dictList = LinkedList<Dictionary>()
        val (extracted, nonExtracted) = getAvailableDictsForLocale(locale, context, useEmojiDict)
        extracted.sortedBy { !it.name.endsWith(DictionaryInfoUtils.USER_DICTIONARY_SUFFIX) }.forEach {
            // we sort to have user dicts first, so they have priority over internal dicts of the same type
            checkAndAddDictionaryToListIfNewType(it, dictList, locale)
        }
        nonExtracted.forEach { filename ->
            val type = filename.substringBefore("_")
            if (dictList.any { it.mDictType == type }) return@forEach
            val extractedFile = DictionaryInfoUtils.extractAssetsDictionary(filename, locale, context) ?: return@forEach
            checkAndAddDictionaryToListIfNewType(extractedFile, dictList, locale)
        }
        return dictList
    }

    fun getAvailableDictsForLocale(locale: Locale, context: Context, useEmojiDict: Boolean): Pair<Array<out File>, List<String>> {
        // Zomi AI Keyboard: compile the bundled Zomi wordlist into a binary dictionary
        // on first use, so Zomi word suggestions work out of the box.
        ensureZomiDictionary(context, locale)
        var cachedDicts = DictionaryInfoUtils.getCachedDictsForLocale(locale, context)
        if (!useEmojiDict) cachedDicts = cachedDicts.filter { it.name.substringBefore("_") != Dictionary.TYPE_EMOJI }.toTypedArray()

        val nonExtractedDicts = mutableListOf<String>()
        DictionaryInfoUtils.getAssetsDictionaryList(context)
            // file name is <type>_<language tag>.dict
            ?.groupBy { it.substringBefore("_") }
            ?.forEach { (dictType, dicts) ->
                if (cachedDicts.any { it.name == "$dictType.dict" })
                    return@forEach // dictionary is already extracted (can't be old because of cleanup on upgrade)
                val bestMatch = LocaleUtils.getBestMatch(locale, dicts) {
                    DictionaryInfoUtils.extractLocaleFromAssetsDictionaryFile(it)
                } ?: return@forEach
                nonExtractedDicts.add(bestMatch)
            }
        return cachedDicts to nonExtractedDicts
    }

    /** Zomi AI Keyboard: compile the bundled Zomi wordlist into a binary dictionary
     *  the first time Zomi is used, so word suggestions work out of the box.
     *  Runs only once (skipped when main.dict already exists) and never breaks
     *  keyboard startup: any failure is logged and ignored. */
    @Synchronized
    private fun ensureZomiDictionary(context: Context, locale: Locale) {
        if (locale.language != "ctd") return
        try {
            val cacheDirPath = DictionaryInfoUtils.getCacheDirectoryForLocale(locale, context) ?: return
            val mainDict = File(cacheDirPath, "main.dict")
            if (mainDict.exists()) return
            val tempFile = File.createTempFile("zomi-list-", ".combined", context.cacheDir)
            val pending = File.createTempFile("zomi-dict-", ".tmp", mainDict.parentFile)
            try {
                context.assets.open("wordlists/main_ctd.combined").use { input ->
                    tempFile.outputStream().use { output -> input.copyTo(output) }
                }
                val fusionDict = DictIO.readCombinedDictionary(tempFile.absolutePath)
                DictIO.writeBinaryDictionary(pending.absolutePath, fusionDict)
                check(pending.renameTo(mainDict))
            } finally {
                tempFile.delete()
                pending.delete()
            }
        } catch (e: Exception) {
            Log.e("DictionaryFactory", "Could not compile bundled Zomi dictionary", e)
        }
    }

    /**
     * add dictionary created from [file] to [dicts]
     * if [file] cannot be loaded it is deleted
     * if the dictionary type already exists in [dicts], the [file] is skipped
     */
    private fun checkAndAddDictionaryToListIfNewType(file: File, dicts: MutableList<Dictionary>, locale: Locale) {
        val dictionary = getDictionary(file, locale) ?: return
        if (dicts.any { it.mDictType == dictionary.mDictType }) {
            dictionary.close()
            return
        }
        dicts.add(dictionary)
    }

    @JvmStatic
    fun getDictionary(
        file: File,
        locale: Locale
    ): Dictionary? {
        if (!file.isFile) return null
        val header = DictionaryInfoUtils.getDictionaryFileHeaderOrNull(file)
        if (header == null) {
            killDictionary(file)
            return null
        }
        val dictType = header.mIdString.split(":").first()
        val readOnlyBinaryDictionary = ReadOnlyBinaryDictionary(
            file.absolutePath, 0, file.length(), false, locale, dictType
        )

        if (readOnlyBinaryDictionary.isValidDictionary) {
            if (locale.language == "ko") {
                // Use KoreanDictionary for Korean locale
                return KoreanDictionary(readOnlyBinaryDictionary)
            }
            return readOnlyBinaryDictionary
        }
        readOnlyBinaryDictionary.close()
        killDictionary(file)
        return null
    }

    private fun killDictionary(file: File) {
        Log.e("DictionaryFactory", "could not load dictionary ${file.parentFile?.name}/${file.name}, deleting")
        file.delete()
    }
}

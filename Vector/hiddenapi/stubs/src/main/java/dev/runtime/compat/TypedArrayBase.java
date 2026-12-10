package dev.runtime.compat;

import android.content.res.Resources;
import android.content.res.TypedArray;

/**
 * This class is used as super class of XResources.XTypedArray.
 *
 * This implementation isn't included in the .dex file. Instead, it's created on the device.
 * Usually, it will extend TypedArray, but some ROMs use their own TypedArray subclass.
 * In that case, TypedArrayBase will extend the ROM's subclass in an attempt to increase
 * compatibility.
 */
public class TypedArrayBase extends TypedArray {
	/** Dummy, will never be called (objects are transferred to this class only). */
	protected TypedArrayBase(Resources resources) {
		super(resources);
		throw new UnsupportedOperationException();
	}
}

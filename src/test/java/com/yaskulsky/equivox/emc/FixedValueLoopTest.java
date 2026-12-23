package com.yaskulsky.equivox.emc;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.yaskulsky.equivox.api.mapper.arithmetic.IValueArithmetic;
import com.yaskulsky.equivox.api.mapper.collector.IExtendedMappingCollector;
import com.yaskulsky.equivox.emc.arithmetic.HiddenBigFractionArithmetic;
import com.yaskulsky.equivox.emc.collector.LongToBigFractionCollector;
import com.yaskulsky.equivox.emc.generator.BigFractionToLongGenerator;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.apache.commons.math3.fraction.BigFraction;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Fixed values of craftable items")
class FixedValueLoopTest {

	private static final String DEFAULTS = "/data/equivox/pe_custom_conversions/defaults.json";

	@Test
	@DisplayName("A crafted name tag is not worth more than the paper and nugget it is made of")
	void nameTag() throws IOException {
		SimpleGraphMapper<String, BigFraction, IValueArithmetic<BigFraction>> mapper = new SimpleGraphMapper<>(new HiddenBigFractionArithmetic());
		IExtendedMappingCollector<String, Long, IValueArithmetic<BigFraction>> collector = new LongToBigFractionCollector<>(mapper);
		//The fixed values we ship
		try (InputStream stream = FixedValueLoopTest.class.getResourceAsStream(DEFAULTS)) {
			Assertions.assertNotNull(stream, DEFAULTS);
			JsonObject json = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
			for (JsonElement element : json.getAsJsonObject("values").getAsJsonArray("before")) {
				JsonObject value = element.getAsJsonObject();
				if (value.has("id")) {
					collector.setValueBefore(value.get("id").getAsString(), value.get("emc_value").getAsLong());
				}
			}
		}
		collector.setValueBefore("minecraft:iron_ingot", 256L);
		//Vanilla recipes
		collector.addConversion(3, "minecraft:paper", List.of("minecraft:sugar_cane", "minecraft:sugar_cane", "minecraft:sugar_cane"));
		collector.addConversion(9, "minecraft:iron_nugget", List.of("minecraft:iron_ingot"));
		collector.addConversion(1, "minecraft:name_tag", List.of("minecraft:paper", "minecraft:iron_nugget"));

		Object2LongMap<String> values = new BigFractionToLongGenerator<>(mapper).generateValues();
		long cost = values.getLong("minecraft:paper") + values.getLong("minecraft:iron_nugget");
		Assertions.assertTrue(cost > 0);
		Assertions.assertEquals(cost, values.getLong("minecraft:name_tag"));
	}
}

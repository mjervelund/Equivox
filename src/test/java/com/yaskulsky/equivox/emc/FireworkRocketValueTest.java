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
import java.util.ArrayList;
import java.util.List;
import org.apache.commons.math3.fraction.BigFraction;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Value of firework rockets")
class FireworkRocketValueTest {

	private static final String DEFAULTS = "/data/equivox/pe_custom_conversions/defaults.json";
	private static final String ROCKET = "minecraft:firework_rocket";

	@Test
	@DisplayName("Three crafted rockets are not worth more than the paper and gunpowder they are made of")
	void craftedRockets() throws IOException {
		SimpleGraphMapper<String, BigFraction, IValueArithmetic<BigFraction>> mapper = new SimpleGraphMapper<>(new HiddenBigFractionArithmetic());
		IExtendedMappingCollector<String, Long, IValueArithmetic<BigFraction>> collector = new LongToBigFractionCollector<>(mapper);
		try (InputStream stream = FireworkRocketValueTest.class.getResourceAsStream(DEFAULTS)) {
			Assertions.assertNotNull(stream, DEFAULTS);
			JsonObject json = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
			//The fixed values we ship
			for (JsonElement element : json.getAsJsonObject("values").getAsJsonArray("before")) {
				JsonObject value = element.getAsJsonObject();
				if (value.has("id")) {
					collector.setValueBefore(value.get("id").getAsString(), value.get("emc_value").getAsLong());
				}
			}
			//The conversions we ship for rockets
			for (JsonElement group : json.getAsJsonObject("groups").asMap().values()) {
				for (JsonElement element : group.getAsJsonObject().getAsJsonArray("conversions")) {
					JsonObject conversion = element.getAsJsonObject();
					JsonObject output = conversion.getAsJsonObject("output");
					if (output.has("id") && output.get("id").getAsString().equals(ROCKET)) {
						List<String> ingredients = new ArrayList<>();
						for (JsonElement ingredient : conversion.getAsJsonArray("ingredients")) {
							ingredients.add(ingredient.getAsJsonObject().get("id").getAsString());
						}
						collector.addConversion(conversion.has("count") ? conversion.get("count").getAsInt() : 1, ROCKET, ingredients);
					}
				}
			}
		}
		//Vanilla recipes
		collector.addConversion(3, "minecraft:paper", List.of("minecraft:sugar_cane", "minecraft:sugar_cane", "minecraft:sugar_cane"));
		collector.addConversion(3, ROCKET, List.of("minecraft:gunpowder", "minecraft:paper"));

		Object2LongMap<String> values = new BigFractionToLongGenerator<>(mapper).generateValues();
		long cost = values.getLong("minecraft:paper") + values.getLong("minecraft:gunpowder");
		long rocket = values.getLong(ROCKET);
		Assertions.assertTrue(rocket > 0, "rockets have a value");
		Assertions.assertTrue(3 * rocket <= cost, "3 rockets worth " + 3 * rocket + " cost " + cost);
	}
}

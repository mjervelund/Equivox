package com.yaskulsky.equivox.gameObjs.block_entities;

import com.yaskulsky.equivox.api.block_entity.IRelay;
import com.yaskulsky.equivox.api.capabilities.PECapabilities;
import com.yaskulsky.equivox.api.capabilities.block_entity.IEmcStorage;
import com.yaskulsky.equivox.api.capabilities.item.IItemEmcHolder;
import com.yaskulsky.equivox.api.proxy.IEMCProxy;
import com.yaskulsky.equivox.config.EquivoxConfig;
import com.yaskulsky.equivox.emc.FuelMapper;
import com.yaskulsky.equivox.gameObjs.EnumCollectorTier;
import com.yaskulsky.equivox.gameObjs.container.CollectorMK1Container;
import com.yaskulsky.equivox.gameObjs.container.slots.SlotPredicates;
import com.yaskulsky.equivox.gameObjs.registration.impl.BlockEntityTypeRegistryObject;
import com.yaskulsky.equivox.gameObjs.registries.PEBlockEntityTypes;
import com.yaskulsky.equivox.gameObjs.registries.PEBlocks;
import com.yaskulsky.equivox.utils.Constants;
import com.yaskulsky.equivox.utils.ItemHelper;
import com.yaskulsky.equivox.utils.text.TextComponentUtil;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.network.chat.Component;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.capabilities.ICapabilityProvider;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;
import com.yaskulsky.equivox.api.inventory.PEItemStacksHandler;
import com.yaskulsky.equivox.utils.PECombinedItemStacks;
import net.neoforged.neoforge.transfer.RangedResourceHandler;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Range;

public class CollectorMK1BlockEntity extends EmcBlockEntity implements MenuProvider {

	public static final ICapabilityProvider<CollectorMK1BlockEntity, @Nullable Direction, ResourceHandler<ItemResource>> INVENTORY_PROVIDER = (collector, side) -> {
		ResourceHandler<ItemResource> handler;
		if (side == null) {
			handler = collector.joined;
		} else if (side.getAxis().isVertical()) {
			handler = collector.automationAuxSlots;
		} else {
			handler = collector.automationInput;
		}
		return handler;
	};

	private final PEItemStacksHandler input = new StackHandler(getInvSize()) {
		@Override
		protected void onContentsChanged(int slot) {
			super.onContentsChanged(slot);
			needsCompacting = true;
		}
	};
	private final StackHandler auxSlots = new StackHandler(3) {
		@Override
		protected void onContentsChanged(int slot) {
			super.onContentsChanged(slot);
			if (slot == UPGRADING_SLOT) {
				needsCompacting = true;
				upgradingEmpty = getResource(UPGRADING_SLOT).isEmpty();
			}
		}
	};
	//The upgrading slot followed by the input. PECombinedItemStacks cannot set a slot of a ranged handler (it throws), so
	// sorting writes to the inventories themselves
	private final PECombinedItemStacks toSort = new PECombinedItemStacks(RangedResourceHandler.of(auxSlots, UPGRADING_SLOT, UPGRADING_SLOT + 1), input) {
		@Override
		public void set(int index, ItemResource resource, int amount) {
			if (index == 0) {
				auxSlots.set(UPGRADING_SLOT, resource, amount);
			} else {
				input.set(index - 1, resource, amount);
			}
		}
	};
	public static final int UPGRADING_SLOT = 0;
	public static final int UPGRADE_SLOT = 1;
	public static final int LOCK_SLOT = 2;

	private final WrappedItemHandler automationAuxSlots;
	private final WrappedItemHandler automationInput;
	private final ResourceHandler<ItemResource> joined;

	private final long emcGen;

	private double unprocessedEMC;
	private boolean hasChargeableItem;
	private boolean hasFuel;
	//Start as needing to check for compacting when loaded
	private boolean needsCompacting = true;
	//Ticks since the collector last generated and sent EMC (see tickServer)
	private int pendingTicks;
	//Whether the upgrading slot is empty, kept here so the ticks that skip work do not read the inventory
	private boolean upgradingEmpty = true;

	public CollectorMK1BlockEntity(BlockPos pos, BlockState state) {
		this(PEBlockEntityTypes.COLLECTOR, pos, state, EnumCollectorTier.MK1);
	}

	public CollectorMK1BlockEntity(BlockEntityTypeRegistryObject<? extends CollectorMK1BlockEntity> type, BlockPos pos, BlockState state, EnumCollectorTier tier) {
		super(type, pos, state, tier.getStorage());
		this.emcGen = tier.getGenRate();
		this.automationInput = new WrappedItemHandler(input, WrappedItemHandler.WriteMode.IN) {
			@Override
			public int insert(int index, ItemResource resource, int amount, net.neoforged.neoforge.transfer.transaction.TransactionContext transaction) {
				return !resource.isEmpty() && SlotPredicates.COLLECTOR_INV.test(resource.toStack()) ? super.insert(index, resource, amount, transaction) : 0;
			}
		};
		this.automationAuxSlots = new WrappedItemHandler(auxSlots, WrappedItemHandler.WriteMode.OUT) {
			@Override
			public int extract(int index, ItemResource resource, int amount, net.neoforged.neoforge.transfer.transaction.TransactionContext transaction) {
				return index == UPGRADE_SLOT ? super.extract(index, resource, amount, transaction) : 0;
			}
		};
		this.joined = new PECombinedItemStacks(automationInput, automationAuxSlots);
	}

	@Override
	protected boolean canAcceptEmc() {
		//Collector accepts EMC from providers if it has fuel/chargeable. Otherwise, it sends it to providers
		return hasFuel || hasChargeableItem;
	}

	public ResourceHandler<ItemResource> getInput() {
		return input;
	}

	public ResourceHandler<ItemResource> getAux() {
		return auxSlots;
	}

	protected int getInvSize() {
		return 8;
	}

	private ItemStack getUpgraded() {
		return auxSlots.getStackInSlot(UPGRADE_SLOT);
	}

	private ItemStack getLock() {
		return auxSlots.getStackInSlot(LOCK_SLOT);
	}

	private ItemStack getUpgrading() {
		return auxSlots.getStackInSlot(UPGRADING_SLOT);
	}

	public void clearLocked() {
		auxSlots.setStackInSlot(LOCK_SLOT, ItemStack.EMPTY);
	}

	@Override
	protected boolean emcAffectsComparators() {
		return true;
	}

	@Override
	protected int emcComparatorLevel() {
		//With an item in the upgrading slot the comparator shows the item's charge or the fuel progress (see Collector#getAnalogOutputSignal)
		return auxSlots.getResource(UPGRADING_SLOT).isEmpty() ? super.emcComparatorLevel() : -1;
	}

	public static void tickServer(Level level, BlockPos pos, BlockState state, CollectorMK1BlockEntity collector) {
		if (collector.needsCompacting) {
			ItemHelper.compactInventory(collector.toSort, collector.toSort);
			collector.needsCompacting = false;
		}
		collector.pendingTicks++;
		int interval = EquivoxConfig.server.misc.collectorTickInterval.get();
		if (interval > 1 && collector.upgradingEmpty && collector.pendingTicks < interval
			&& Math.floorMod(level.getGameTime() + pos.hashCode(), interval) != 0) {
			//With nothing to upgrade or charge a collector only generates EMC and sends it to its neighbours, so do that every
			// interval ticks for all the ticks since the last time (same EMC per hour). The position spreads a farm's
			// collectors over the interval.
			return;
		}
		int ticks = collector.pendingTicks;
		collector.pendingTicks = 0;
		collector.checkFuelOrKlein();
		collector.updateEmc(level, pos, ticks);
		collector.rotateUpgraded();
		collector.updateComparators(level, pos);
	}

	private void rotateUpgraded() {
		ItemStack upgraded = getUpgraded();
		if (!upgraded.isEmpty()) {
			ItemStack lock = getLock();
			if (lock.isEmpty() || upgraded.getItem() != lock.getItem() || upgraded.getCount() >= upgraded.getMaxStackSize()) {
				auxSlots.setStackInSlot(UPGRADE_SLOT, PEItemStacksHandler.insertStackedRemainder(input, upgraded.copy(), false));
			}
		}
	}

	private void checkFuelOrKlein() {
		ItemStack upgrading = getUpgrading();
		if (!upgrading.isEmpty()) {
			IItemEmcHolder emcHolder = upgrading.getCapability(PECapabilities.EMC_HOLDER_ITEM_CAPABILITY);
			if (emcHolder != null) {
				if (emcHolder.getNeededEmc(upgrading) > 0) {
					hasChargeableItem = true;
					hasFuel = false;
				} else {
					hasChargeableItem = false;
				}
			} else {
				hasFuel = FuelMapper.isStackFuel(upgrading);
				hasChargeableItem = false;
			}
		} else {
			hasFuel = false;
			hasChargeableItem = false;
		}
	}

	/**
	 * @param ticks The number of ticks since the last call: the EMC generated, sent and charged is that of this many ticks
	 */
	private void updateEmc(@NotNull Level level, @NotNull BlockPos pos, int ticks) {
		if (!this.hasMaxedEmc()) {
			unprocessedEMC += emcGen * ticks * (getSunLevel(level, pos) / 320.0f);
			if (unprocessedEMC >= 1) {
				//Force add the EMC regardless of if we can receive EMC from external sources
				unprocessedEMC -= forceInsertEmc((long) unprocessedEMC, EmcAction.EXECUTE);
			}
			//Note: We don't need to recheck comparators because it doesn't take the unprocessed emc into account
			markDirty(level, pos, false);
		}

		if (this.getStoredEmc() > 0) {
			ItemStack upgrading = getUpgrading();
			if (hasChargeableItem) {
				IItemEmcHolder emcHolder = upgrading.getCapability(PECapabilities.EMC_HOLDER_ITEM_CAPABILITY);
				if (emcHolder != null) {
					long actualInserted = emcHolder.insertEmc(upgrading, Math.min(getStoredEmc(), emcGen * ticks), EmcAction.EXECUTE);
					forceExtractEmc(actualInserted, EmcAction.EXECUTE);
					if (actualInserted > 0) {
						//getUpgrading is a copy of the slot, so store the charged stack
						auxSlots.setStackInSlot(UPGRADING_SLOT, upgrading);
					}
				}
				return;
			} else if (hasFuel) {
				ItemStack fuelUpgrade = FuelMapper.getFuelUpgrade(upgrading);
				if (!fuelUpgrade.isEmpty()) {
					ItemStack lock = getLock();
					ItemStack result = lock.isEmpty() ? fuelUpgrade : lock.copy();

					long upgradeCost = IEMCProxy.INSTANCE.getValue(result) - IEMCProxy.INSTANCE.getValue(upgrading);

					if (upgradeCost >= 0 && this.getStoredEmc() >= upgradeCost) {
						ItemStack upgrade = getUpgraded();

						if (upgrade.isEmpty()) {
							forceExtractEmc(upgradeCost, EmcAction.EXECUTE);
							auxSlots.setStackInSlot(UPGRADE_SLOT, result);
							//getUpgrading/getUpgraded are copies of the slots, so store the changed stacks
							upgrading.shrink(1);
							auxSlots.setStackInSlot(UPGRADING_SLOT, upgrading);
						} else if (result.is(upgrade.getItem()) && upgrade.getCount() < upgrade.getMaxStackSize()) {
							forceExtractEmc(upgradeCost, EmcAction.EXECUTE);
							upgrade.grow(1);
							upgrading.shrink(1);
							auxSlots.setStackInSlot(UPGRADE_SLOT, upgrade);
							auxSlots.setStackInSlot(UPGRADING_SLOT, upgrading);
						}
					}
					return;
				}
			}
			//Only send EMC when we are not upgrading fuel or charging an item
			long toSend = Math.min(this.getStoredEmc(), emcGen * ticks);
			this.sendToAllAcceptors(level, pos, toSend);
			sendRelayBonus(level, pos, ticks);
		}
	}

	@Range(from = 0, to = Long.MAX_VALUE)
	public long getEmcToNextGoal() {
		ItemStack lock = getLock();
		ItemStack upgrading = getUpgrading();
		long targetEmc;
		if (lock.isEmpty()) {
			targetEmc = IEMCProxy.INSTANCE.getValue(FuelMapper.getFuelUpgrade(upgrading));
		} else {
			targetEmc = IEMCProxy.INSTANCE.getValue(lock);
		}
		return Math.max(targetEmc - IEMCProxy.INSTANCE.getValue(upgrading), 0);
	}

	public long getItemCharge() {
		ItemStack upgrading = getUpgrading();
		IItemEmcHolder emcHolder = upgrading.getCapability(PECapabilities.EMC_HOLDER_ITEM_CAPABILITY);
		if (emcHolder != null) {
			return emcHolder.getStoredEmc(upgrading);
		}
		return -1;
	}

	public double getItemChargeProportion() {
		long charge = getItemCharge();
		if (charge <= 0) {
			return -1;
		}
		ItemStack upgrading = getUpgrading();
		IItemEmcHolder emcHolder = upgrading.getCapability(PECapabilities.EMC_HOLDER_ITEM_CAPABILITY);
		if (emcHolder == null) {
			return -1;
		}
		long max = emcHolder.getMaximumEmc(upgrading);
		if (charge >= max) {
			return 1;
		}
		return (double) charge / max;
	}

	public int getSunLevel() {
		return level == null ? 0 : getSunLevel(level, worldPosition);
	}

	public static int getSunLevel(@NotNull Level level, @NotNull BlockPos pos) {
		if (level.dimension() == Level.NETHER) {
			return 16;
		}
		return level.getMaxLocalRawBrightness(pos.above()) + 1;
	}

	public double getFuelProgress() {
		ItemStack upgrading = getUpgrading();
		if (!FuelMapper.isStackFuel(upgrading)) {
			return 0;
		}
		long reqEmc;
		ItemStack lock = getLock();
		if (!lock.isEmpty()) {
			reqEmc = IEMCProxy.INSTANCE.getValue(lock) - IEMCProxy.INSTANCE.getValue(upgrading);
			if (reqEmc < 0) {
				return 0;
			}
		} else {
			ItemStack fuelUpgrade = FuelMapper.getFuelUpgrade(upgrading);
			if (fuelUpgrade.isEmpty()) {
				return 0;
			}
			reqEmc = IEMCProxy.INSTANCE.getValue(fuelUpgrade) - IEMCProxy.INSTANCE.getValue(upgrading);
		}
		if (getStoredEmc() >= reqEmc) {
			return 1;
		}
		return (double) getStoredEmc() / reqEmc;
	}

	@Override
	public void loadAdditional(@NotNull ValueInput input) {
		super.loadAdditional(input);
		unprocessedEMC = input.getDoubleOr("unprocessed_emc", 0);
		pendingTicks = input.getIntOr("pending_ticks", 0);
		this.input.deserialize(input.childOrEmpty("input"));
		auxSlots.deserialize(input.childOrEmpty("aux_slots"));
		upgradingEmpty = auxSlots.getResource(UPGRADING_SLOT).isEmpty();
	}

	@Override
	protected void saveAdditional(@NotNull ValueOutput output) {
		super.saveAdditional(output);
		output.putDouble("unprocessed_emc", unprocessedEMC);
		if (pendingTicks > 0) {
			output.putInt("pending_ticks", pendingTicks);
		}
		this.input.serialize(output.child("input"));
		auxSlots.serialize(output.child("aux_slots"));
	}

	/**
	 * Gives each neighbouring relay its bonus once per tick of the given number of ticks.
	 */
	private void sendRelayBonus(@NotNull Level level, @NotNull BlockPos pos, int ticks) {
		for (Direction dir : Constants.DIRECTIONS) {
			//Our relays expose themselves as their EMC storage on every side, so use the cached neighbour lookup instead of
			// looking up the six neighbouring block entities every tick
			IEmcStorage neighbour = getAcceptor(level, pos, dir);
			if (neighbour instanceof IRelay relay) {
				BlockPos relayPos = pos.relative(dir);
				for (int i = 0; i < ticks; i++) {
					relay.addBonus(level, relayPos);
				}
			}
		}
	}

	@NotNull
	@Override
	public AbstractContainerMenu createMenu(int windowId, @NotNull Inventory playerInventory, @NotNull Player playerIn) {
		return new CollectorMK1Container(windowId, playerInventory, this);
	}

	@NotNull
	@Override
	public Component getDisplayName() {
		return TextComponentUtil.build(PEBlocks.COLLECTOR);
	}

	@Override
	protected ResourceHandler<ItemResource> getContentsToDrop() {
		//The lock slot only shows what to make
		clearLocked();
		return joined;
	}
}